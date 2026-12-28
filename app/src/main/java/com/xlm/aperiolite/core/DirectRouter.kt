package com.xlm.aperiolite.core

import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.safe

// 高频常量正则统一缓存（避免函数内重复编译）
private val cachedOptRegexDirectRouter1 by lazy { Regex("[；;。\\n，,、]|然后|接着|顺便|还有") }
private val cachedOptRegexDirectRouter2 by lazy { Regex("[，,。]") }

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexDirectRouter1 by lazy { Regex("角色[：:]") }
private val cachedRegexDirectRouter2 by lazy { Regex("^(?:来|整|做|拍)(?:一)?段.{2,40}$") }
private val cachedRegexDirectRouter3 by lazy { Regex("[0-9零一二两三四五六七八九十]{1,3}\\s*[:：点时]") }
private val cachedRegexDirectRouter4 by lazy { Regex("(分钟|小时|半小时|一刻钟)后") }
// 名字必须捕获（group1）：漏括号时 group1 取到动词
// 「打开」，被第二动作词拦下，「把微信打开」整类不直达
private val cachedRegexDirectRouter5 by lazy { Regex("^把(.{1,20}?)(打开|开启|启动)(一下)?[。！!]?$") }

// 2026-12-23 重架构第一步：自 Core.kt 机械搬移（同包，行为不变）。

/**
 * 第一层：极窄直达路由（2026-12-24 去规则化瘦身，用户
 * 定死模型为主、工具只能辅助）。不再全工具子串扫描抢答：
 * 只有确定性 100% 的形状才直达——句首明确命令
 * （HEAD_TOOLS）、填入插件（RecordEntryRouter）、画面
 * 提示词/自然生成明确形状、电量/时间等只读明确查询、
 * 打开/开启/启动+精确应用名（再由 tool.match 验证）。
 * 带语境/省略/情绪/反问/多步复合的句子一律返回 null
 * 放行模型结合状态摘要理解，不靠规则猜。
 * 单个工具 available/match 抛异常只跳过它；返回统一包
 * SafeTool，后面确认卡 describe、执行 run 都不会被坏
 * 插件拖闪退。禁止级（BLOCK）不直达，落模型层闸门明说。
 */
object DirectRouter {
    // 否定保留的理由：这是听懂用户叫停，不是限制模型——
    // 用户明说不要/别/不用/无需/不想办某件，照办才是
    // 违背指令。只认首句单分句明确否定（见 isNegated），
    // 混合指令/内容正文/例外词都不算；直达层用它把句子
    // 交给模型理解，模型层若再拿它一票否决所有工具
    // （Tools.modelCallBlockReason）应改按被否定动作匹配，
    // 不在本文件范围，报告已标注。
    private val NEGATIVE_WORDS =
        listOf("不要", "别", "不用", "无需", "不想", "禁止", "不许")
    // 这些含否定字但不是禁止办事，先摘掉再判。「别」是
    // 子串匹配，复合词不摘会误伤：「识别一下这张图」
    // 「特别说明，打开微信」「区别在哪」曾被判成叫停，
    // 直达不走、模型调任何工具都被硬闸门拦。「要不要」
    // 是疑问不是不要，摘掉后交模型理解（疑问不硬拦）。
    // 真禁止仍拦：「别识别错了」摘掉识别后还剩「别」。
    private val NEGATIVE_EXCEPTIONS =
        listOf("不要紧", "别担心", "别忘了", "别忘记", "别忘", "不用谢",
            "不客气", "别客气", "要不要",
            "特别", "区别", "别人", "告别", "类别", "性别",
            "识别", "别墅", "别致", "分别", "差别", "级别",
            "别名", "派别", "别称", "送别", "久别", "别离",
            "别扭")
    // 内容型句首：触发词之后的正文是内容，里面的否定/
    // 怎么/为什么是被记/被译/被搜的东西，不是叫停/提问
    // （「记一下别迟到」「翻译一下别走」「搜索不要钱的
    // 游戏」「提醒我明天别忘带伞」曾全被判叫停）。
    private val CONTENT_HEADS = listOf(
        "记一下", "记下来", "随手记", "记个事", "备忘",
        "提醒我", "提醒一下", "到点叫我", "到时候叫我",
        "翻译", "译一下", "搜索", "搜一下", "搜搜",
        "查一下", "生成", "制作", "画一张", "写一篇",
        "写个", "保存为", "存成", "填入", "录入", "登记",
        "念一下", "读一下", "朗读", "记账", "记一笔")
    private val PART_SPLIT_RE =
        cachedOptRegexDirectRouter1
    // 概念疑问基础词表（问原理/方式/教程不是办事指令）：
    // 以前 PcControl/Workflow/BuiltinPlugins/FileOffice/
    // ImageEdit/VideoWatermark/Tools 各写一份近同清单，现收
    // 一处；各工具特有词走 extraWords 传入。
    // 2026-12-24 收窄：删「能不能/可不可以」（那是请求形，
    // 不是问原理，拦它等于教用户换说法）；怎么/为什么/
    // 如何/是什么只在句首附近算概念疑问（见 isConceptQuestion），
    // 正文后段带这些词是内容。概念判定只用于直达层防
    // 误触发抢答（把句子交给模型），不拦模型调工具。
    private val CONCEPT_HEAD_WORDS = listOf(
        "怎么", "为什么", "如何", "是什么", "什么意思")
    private val CONCEPT_ANYWHERE_WORDS = listOf(
        "教程", "区别", "原理")
    private val CONCEPT_QUESTION_WORDS =
        CONCEPT_HEAD_WORDS + CONCEPT_ANYWHERE_WORDS
    // 标 Risk.SAFE 但含写分支的工具：疑问句不许直达真执行
    // （2026-12-17 全功能模拟审计发现：「删除对话…吗」会真删）。
    private val QUESTION_WRITE_TOOLS = setOf(
        "chat_manage", "memory_tools", "qualifier_tools",
        "worldbook_manage",
        "skill_manage", "goal_plan", "coding_suite",
        "context_limiter", "custom_prompt", "workspace_bind",
        "tts_settings", "chat_branch", "proactive_messages",
        "agent_mode", "diagnostics_export", "browser_scroll",
        // 存储清理标 SAFE 但含真删分支：疑问句不许直达删
        "storage_advice")
    // 内容型/动作型句首触发词 -> 工具：句首已经说清办什么，
    // 正文里再出现「电量/现在几点」这类 SAFE 子串也不能抢。
    // 如「翻译电量」是翻译、「搜索现在几点」是搜索、
    // 「在电脑上打字 电量」是打字、「明天7点提醒我查电量」是提醒。
    // 长词在前，免得「打开」先于「打开手电筒」命中。
    private val HEAD_TOOLS: List<Pair<String, String>> = listOf(
        // 限定词命令句首优先：免得「记住这条限定…」被记忆
        // 工具的「记住」先接走存成普通记忆
        "记住这条限定" to "qualifier_tools",
        "加一条限定词" to "qualifier_tools",
        "添加限定词" to "qualifier_tools",
        "删掉限定词" to "qualifier_tools",
        "删除限定词" to "qualifier_tools",
        "关掉限定词" to "qualifier_tools",
        "打开限定词" to "qualifier_tools",
        "列出限定词" to "qualifier_tools",
        "恢复默认限定词" to "qualifier_tools",
        "导出全部插件" to "plugin_file_io",
        "导出所有插件" to "plugin_file_io",
        "在浏览器打开" to "browser_open",
        "浏览器打开" to "browser_open",
        "网页填写" to "browser_fill",
        "网页点击" to "browser_click",
        "网页多步" to "browser_steps",
        "删除下载目录" to "delete_files",
        "删除对话" to "chat_manage", "删掉对话" to "chat_manage",
        // 清理垃圾句首明确命令（定死能力不回归）：只认
        // 句首形状，疑问尾巴由 route 的疑问守卫拦下放行模型
        "清理手机垃圾" to "storage_advice",
        "清除手机垃圾" to "storage_advice",
        "清理垃圾" to "storage_advice",
        "清除垃圾" to "storage_advice",
        "清理缓存" to "storage_advice",
        "清除缓存" to "storage_advice",
        "清缓存" to "storage_advice", "清垃圾" to "storage_advice",
        "扫描手机文件" to "storage_advice",
        "扫描存储" to "storage_advice",
        "存储概览" to "storage_advice",
        "删除文件" to "delete_files", "删掉文件" to "delete_files",
        "删除安装包" to "delete_files", "清理安装包" to "delete_files",
        "删除apk" to "delete_files", "删掉apk" to "delete_files",
        "删除副本" to "delete_files", "清理副本" to "delete_files",
        "移动文件" to "move_file", "复制文件" to "copy_file",
        "拷贝文件" to "copy_file", "写文件" to "write_file",
        "写入文件" to "write_file", "新建文件夹" to "make_directory",
        "创建文件夹" to "make_directory",
        "终端执行" to "terminal", "运行命令" to "terminal",
        "Shizuku执行" to "shizuku_cmd", "shizuku执行" to "shizuku_cmd",
        "根执行" to "root_cmd", "用根执行" to "root_cmd",
        "创建工作流" to "workflow_manage",
        "新建工作流" to "workflow_manage",
        "新建自动化" to "workflow_manage",
        "建计划" to "long_task_plan", "新建计划" to "long_task_plan",
        "新建日程" to "add_calendar", "加日程" to "add_calendar",
        "发短信给" to "sms_compose", "给号码发短信" to "sms_compose",
        "打电话给" to "dial", "拨打" to "dial",
        "导航到" to "navigate", "导航去" to "navigate",
        "带我去" to "navigate",
        // 视频去水印句首登记排图片去水印前：明说视频的不被
        // 图片工具抢（长词在前，免得短词先命中）
        "视频去水印" to "remove_video_watermark",
        "去掉视频水印" to "remove_video_watermark",
        "去除视频水印" to "remove_video_watermark",
        "把视频里的水印去掉" to "remove_video_watermark",
        "去掉视频里的水印" to "remove_video_watermark",
        "把视频水印去掉" to "remove_video_watermark",
        "视频水印去掉" to "remove_video_watermark",
        "这个视频去水印" to "remove_video_watermark",
        "这条视频去水印" to "remove_video_watermark",
        "去水印" to "remove_watermark", "去除水印" to "remove_watermark",
        "去掉水印" to "remove_watermark", "把水印去掉" to "remove_watermark",
        "照片去水印" to "remove_watermark", "图片去水印" to "remove_watermark",
        // 去界面/贴纸/裁剪本地直达（2026-12-22 真机：附抖音截图
        // 说「去除多余的部分，还有贴纸」没触发，落模型回没通道）
        "去除多余的部分" to "image_crop", "去掉多余的部分" to "image_crop",
        "去除多余部分" to "image_crop", "去掉多余部分" to "image_crop",
        "去除贴纸" to "image_crop", "去掉贴纸" to "image_crop",
        "删掉贴纸" to "image_crop", "去除抖音界面" to "image_crop",
        "去掉抖音界面" to "image_crop", "去除截图边框" to "image_crop",
        "去掉截图边框" to "image_crop", "只留中间" to "image_crop",
        "只留画面" to "image_crop", "只保留画面" to "image_crop",
        "裁剪图片" to "image_crop", "裁剪照片" to "image_crop",
        "裁剪" to "image_crop", "裁掉" to "image_crop",
        "向右转" to "image_rotate", "向左转" to "image_rotate",
        "左右翻转" to "image_rotate", "上下翻转" to "image_rotate",
        "上下颠倒" to "image_rotate", "旋转图片" to "image_rotate",
        "旋转照片" to "image_rotate", "转正" to "image_rotate",
        "加滤镜" to "image_filter", "暖色滤镜" to "image_filter",
        "磨皮" to "image_filter", "美颜" to "image_filter",
        "调亮" to "image_filter", "调暗" to "image_filter",
        "加文字" to "image_text", "加上文字" to "image_text",
        "加水印" to "image_text", "加上水印" to "image_text",
        "加个水印" to "image_text",
        "修图" to "generate_image_ref", "改图" to "generate_image_ref",
        "换背景" to "generate_image_ref", "去背景" to "generate_image_ref",
        "生成图片" to "generate_image", "生成一张图" to "generate_image",
        "生成壁纸" to "generate_image", "画壁纸" to "generate_image",
        "制作视频" to "video_make", "视频一条龙" to "video_make",
        "生成视频" to "generate_video", "生成短视频" to "generate_video",
        "生成一段视频" to "generate_video",
        "做个视频" to "generate_video", "拍个视频" to "generate_video",
        "生成文档" to "make_doc", "存成文件" to "make_doc",
        "复制到剪贴板" to "clipboard_write",
        "分享文字" to "share_text", "分享这段" to "share_text",
        "加密文字" to "text_encrypt", "加密这段" to "text_encrypt",
        "解密文字" to "text_decrypt", "解密这段" to "text_decrypt",
        "朗读这段" to "read_aloud", "念一下这段" to "read_aloud",
        "本地摘要" to "local_summary", "摘要这段" to "local_summary",
        "总结这段" to "local_summary",
        "加待办" to "todo_list", "完成待办" to "todo_list",
        "删除待办" to "todo_list",
        "收藏网址" to "bookmarks", "删网址收藏" to "bookmarks",
        "打开收藏网址" to "bookmarks",
        "存回复模板" to "quick_reply", "删回复模板" to "quick_reply",
        "快捷回复" to "quick_reply",
        "记账" to "ledger", "记一下" to "quick_note",
        "随手记" to "quick_note", "打卡" to "habit_check",
        "翻译成中文" to "translate_text",
        "翻译成英文" to "translate_text",
        "翻译一下" to "translate_text", "翻译这段" to "translate_text",
        "翻译" to "translate_text",
        "GitHub今日热门" to "github_trending",
        "GitHub热门项目" to "github_trending",
        "GitHub Trending" to "github_trending",
        "GitHub热门" to "github_trending",
        "搜索" to "web_search", "搜一下" to "web_search",
        "网上查" to "web_search", "联网查" to "web_search",
        "查一下新闻" to "web_search", "查新闻" to "web_search",
        "看新闻" to "web_search", "看看新闻" to "web_search",
        // 实时信息句首走现有联网搜索（天气已删不新建
        // 功能）：句首先给 web_search，正文里的电量/
        // 时间等 SAFE 子串不许抢；真 match 形状在
        // BuiltinPluginMatch 按 RealtimeFacts 判定
        "查天气" to "web_search", "看天气" to "web_search",
        "今天天气" to "web_search", "明天天气" to "web_search",
        "查股价" to "web_search", "查股票" to "web_search",
        "查汇率" to "web_search", "看热搜" to "web_search",
        "查比分" to "web_search", "查路况" to "web_search",
        "打开手电筒" to "flashlight", "关闭手电筒" to "flashlight",
        "开手电筒" to "flashlight", "关手电筒" to "flashlight",
        "把手电筒打开" to "flashlight", "把手电筒关掉" to "flashlight",
        "把手电筒关闭" to "flashlight", "手电筒打开" to "flashlight",
        "手电筒关掉" to "flashlight", "打开一下手电筒" to "flashlight",
        "开一下手电筒" to "flashlight", "关一下手电筒" to "flashlight",
        "打开闪光灯" to "flashlight", "关闭闪光灯" to "flashlight",
        "开闪光灯" to "flashlight", "关闪光灯" to "flashlight",
        "把闪光灯打开" to "flashlight",
        "把闪光灯关掉" to "flashlight",
        "把闪光灯关闭" to "flashlight",
        // 截断句补全（2026-12-23 真机「打开手电」少个筒）：
        // 手电/闪光/无线都是系统开关截断，句首优先于开应用，
        // 不找同名应用、不落模型空参。长词在前防短词先命中。
        "打开手电" to "flashlight", "关闭手电" to "flashlight",
        "开手电" to "flashlight", "关手电" to "flashlight",
        "把手电打开" to "flashlight", "把手电关掉" to "flashlight",
        "把手电关闭" to "flashlight", "手电打开" to "flashlight",
        "手电关掉" to "flashlight",
        "打开闪光" to "flashlight", "关闭闪光" to "flashlight",
        "开闪光" to "flashlight", "关闪光" to "flashlight",
        "把闪光打开" to "flashlight", "把闪光关掉" to "flashlight",
        "把闪光关闭" to "flashlight", "闪光打开" to "flashlight",
        "闪光关掉" to "flashlight", "闪光关闭" to "flashlight",
        "打开一下手电" to "flashlight", "开一下手电" to "flashlight",
        "关一下手电" to "flashlight",
        "打开灯" to "flashlight", "关掉灯" to "flashlight",
        "把灯打开" to "flashlight", "把灯关掉" to "flashlight",
        "开灯" to "flashlight", "关灯" to "flashlight",
        // 长词在前：WiFi/蓝牙设置须排在打开WiFi/打开蓝牙
        // 之前，否则短词先命中 break，设置条目成死分支
        // （2026-12-24 第4批核查实测3条被遮蔽）。
        "打开WiFi设置" to "open_settings",
        "打开wifi设置" to "open_settings",
        "打开蓝牙设置" to "open_settings",
        "打开WiFi" to "wifi_switch", "关闭WiFi" to "wifi_switch",
        "打开wifi" to "wifi_switch", "关闭wifi" to "wifi_switch",
        "打开Wi-Fi" to "wifi_switch", "关闭Wi-Fi" to "wifi_switch",
        "开WiFi" to "wifi_switch", "关WiFi" to "wifi_switch",
        "打开一下WiFi" to "wifi_switch",
        "关闭一下WiFi" to "wifi_switch",
        "把WiFi打开" to "wifi_switch", "把WiFi关掉" to "wifi_switch",
        "把WiFi关闭" to "wifi_switch",
        "把wifi打开" to "wifi_switch", "把wifi关掉" to "wifi_switch",
        "把wifi关闭" to "wifi_switch",
        "打开无线网" to "wifi_switch", "关闭无线网" to "wifi_switch",
        "打开无线" to "wifi_switch", "关闭无线" to "wifi_switch",
        "打开一下无线" to "wifi_switch",
        "关闭一下无线" to "wifi_switch",
        "开无线" to "wifi_switch", "关无线" to "wifi_switch",
        "把无线打开" to "wifi_switch", "把无线关掉" to "wifi_switch",
        "把无线关闭" to "wifi_switch",
        "音量调到" to "volume", "音量调大" to "volume",
        "音量调小" to "volume", "音量调高" to "volume",
        "音量调低" to "volume", "声音调大" to "volume",
        "声音调小" to "volume", "声音调高" to "volume",
        "声音调低" to "volume",
        "音量大一点" to "volume",
        "音量小一点" to "volume", "声音大一点" to "volume",
        "声音小一点" to "volume", "音量最大" to "volume",
        "音量最小" to "volume", "声音最大" to "volume",
        "声音最小" to "volume", "取消静音" to "volume",
        "静音" to "volume",
        "亮度调到" to "screen_brightness",
        "屏幕亮度" to "screen_brightness",
        "打开勿扰" to "dnd_bluetooth", "关闭勿扰" to "dnd_bluetooth",
        "开勿扰" to "dnd_bluetooth", "关勿扰" to "dnd_bluetooth",
        "打开一下勿扰" to "dnd_bluetooth",
        "关闭一下勿扰" to "dnd_bluetooth",
        "把勿扰打开" to "dnd_bluetooth", "把勿扰关掉" to "dnd_bluetooth",
        "把勿扰关闭" to "dnd_bluetooth",
        "把勿扰模式打开" to "dnd_bluetooth",
        "把勿扰模式关掉" to "dnd_bluetooth",
        "把勿扰模式关闭" to "dnd_bluetooth",
        "打开蓝牙" to "dnd_bluetooth", "关闭蓝牙" to "dnd_bluetooth",
        "打开一下蓝牙" to "dnd_bluetooth",
        "关闭一下蓝牙" to "dnd_bluetooth",
        "开蓝牙" to "dnd_bluetooth", "关蓝牙" to "dnd_bluetooth",
        "把蓝牙打开" to "dnd_bluetooth", "把蓝牙关掉" to "dnd_bluetooth",
        "把蓝牙关闭" to "dnd_bluetooth",
        "亮度调大" to "screen_brightness",
        "亮度调小" to "screen_brightness",
        "亮度调高" to "screen_brightness",
        "亮度调低" to "screen_brightness",
        "亮度亮一点" to "screen_brightness",
        "亮度暗一点" to "screen_brightness",
        "亮度大一点" to "screen_brightness",
        "亮度小一点" to "screen_brightness",
        "把亮度调到" to "screen_brightness",
        "把亮度调大" to "screen_brightness",
        "把亮度调小" to "screen_brightness",
        "把亮度调高" to "screen_brightness",
        "把亮度调低" to "screen_brightness",
        "把屏幕亮度调大" to "screen_brightness",
        "把屏幕亮度调小" to "screen_brightness",
        "把屏幕亮度调高" to "screen_brightness",
        "把屏幕亮度调低" to "screen_brightness",
        "把音量调到" to "volume", "把音量调大" to "volume",
        "把音量调小" to "volume", "把音量调高" to "volume",
        "把音量调低" to "volume",
        "把声音调大" to "volume", "把声音调小" to "volume",
        "把声音调高" to "volume", "把声音调低" to "volume",
        // 虚拟屏语境开应用（2026-12-23 真机「打开虚拟屏
        // 微信」被当应用名找）：句首先给开应用，应用名解析
        // 剥虚拟屏前缀；光说打开虚拟屏/跑代码时开应用
        // match 不成立，照常落当前屏幕/代码预览短名单。
        "打开虚拟屏" to "open_app",
        "在虚拟屏打开" to "open_app",
        "虚拟屏打开" to "open_app",
        "用虚拟屏打开" to "open_app",
        "暂停音乐" to "media_control", "继续播放" to "media_control",
        "播放音乐" to "media_control", "暂停播放" to "media_control",
        "下一首" to "media_control",
        "上一首" to "media_control",
        "截屏保存" to "screenshot_save", "截图保存" to "screenshot_save",
        "保存截屏" to "screenshot_save", "截一下屏" to "screenshot_save",
        "截个屏" to "screenshot_save", "截个图" to "screenshot_save",
        "截屏" to "screenshot_save",
        "截图" to "screenshot_save",
        "打开相机" to "open_camera", "打开照相机" to "open_camera",
        "拍照" to "open_camera",
        "打开相册" to "open_gallery", "看相册" to "open_gallery",
        "打开日历" to "open_calendar", "看日历" to "open_calendar",
        "打开下载目录" to "open_downloads",
        "打开文件管理器" to "open_downloads",
        "打开显示设置" to "open_settings",
        "打开声音设置" to "open_settings",
        "打开电池设置" to "open_settings",
        "打开系统设置" to "open_settings",
        "打开设置" to "open_settings",
        "找文件" to "find_file", "读文件" to "read_file",
        "读取文件" to "read_file", "列目录" to "list_files",
        "列出目录" to "list_files",
        "画一张" to "generate_image", "画一幅" to "generate_image",
        "画一个" to "generate_image", "画一只" to "generate_image",
        "画只" to "generate_image", "画个" to "generate_image",
        "帮我画" to "generate_image", "画" to "generate_image"
    )
    private val POLITE_PREFIXES = listOf(
        "请帮我", "麻烦你", "帮我", "请你", "麻烦", "请",
        "我想", "我要", "帮忙", "给我", "替我", "现在",
        "马上", "立刻", "对了")

    // 疑问不硬拦模型（2026-12-24 用户定死工具/规则
    // 不许限制模型发挥）：原 isQuestionForm 恒 false
    // 死守卫已连同各工具 match/闸门调用一并删除——
    // 「微信能打开吗」「怎么打开微信」讲解、直接办还是
    // 先查后答，模型结合上下文定。直达层防抢答另有窄
    // 形状 isDirectQuestionShape：只决定不走本地直达、
    // 交给模型，是把决定权还给模型，不是拦模型。

    /**
     * 用户原话首句：到第一个句末标点/分号/换行为止。
     * 停止词只看首句——粘贴的模板/长指令正文里「不要旁白」
     * 「别转脸」是内容约束，不是用户叫停，整篇扫描会误拦
     * （2026-12-21 视频分镜模板被判「你说了不要」实测）。
     * 首句内的否定仍全拦：「打开微信，不要删除文件」不直达。
     */
    private fun firstSentence(text: String): String {
        val t = text.trim()
        val idx = t.indexOfFirst { it in "。！？!?；;\n" }
        return if (idx < 0) t else t.substring(0, idx)
    }

    /**
     * 概念疑问判定（直达层防误触发用，不拦模型）：问
     * 原理/方式/教程的句子不走本地直达抢答，交给模型
     * 判断是讲解还是直接办。收窄口径：怎么/为什么/
     * 如何/是什么/什么意思只在首句前 8 字内算（句中
     * 后段是内容，如画面提示词）；教程/区别/原理是
     * 明确概念名词，首句任意位置算；调用方特有词
     * （extraWords）任意位置算。能不能/可不可以是
     * 请求形，不再算概念疑问。
     */
    fun isConceptQuestion(text: String,
                          extraWords: List<String> = emptyList()):
        Boolean {
        // 内容型句首的正文带怎么/为什么是内容不是提问：
        // 「记一下明天问他怎么去」「翻译一下为什么他
        // 没来」整句扫描会误拦。概念词只看指令头。
        val head = stripPoliteHead(text.trim())
        // 概念词紧跟触发词（翻译怎么说）仍是提问；
        // 正文里才出现（翻译一下为什么他没来）是内容
        if (CONTENT_HEADS.any { h ->
                head.startsWith(h) &&
                    CONCEPT_QUESTION_WORDS.none {
                        head.removePrefix(h)
                            .trimStart(' ', '：', ':')
                            .startsWith(it) } })
            return false
        val first = firstSentence(text)
        if (CONCEPT_ANYWHERE_WORDS.any { it in first })
            return true
        if (extraWords.any { it in first }) return true
        return CONCEPT_HEAD_WORDS.any { w ->
            val at = first.indexOf(w)
            at in 0..8
        }
    }

    /**
     * 概念疑问或明确否定（电脑等直达 match 的防误触发
     * 粗筛）：只决定不走本地直达、交给模型，不拦模型
     * 调工具。原版含疑问硬拦+「别」子串粗筛（别担心也
     * 拦），2026-12-24 按模型为主收窄为概念疑问+
     * [isNegated] 的听懂叫停口径（例外词先摘）。
     */
    fun isQuestionOrNegation(text: String): Boolean =
        isConceptQuestion(text) || isNegated(text)

    private fun clauseNegated(clause: String): Boolean {
        var s = clause
        for (ex in NEGATIVE_EXCEPTIONS) s = s.replace(ex, "")
        return NEGATIVE_WORDS.any { it in s }
    }

    /** 首句按逗号/然后等切分句（否定只管它那一分句）。 */
    private fun clausesOf(text: String): List<String> =
        firstSentence(text).split(PART_SPLIT_RE)
            .map { it.trim() }.filter { it.isNotEmpty() }

    /** 没被否定的分句（混合指令里真正要办的那部分）。 */
    fun affirmativeClauses(text: String): List<String> =
        clausesOf(text).filter { !clauseNegated(it) }

    /** 被否定的分句（模型闸门按分句拦对应动作）。 */
    fun negatedClauses(text: String): List<String> =
        clausesOf(text).filter { clauseNegated(it) }

    /**
     * 否定判定：只看首句，例外词先摘掉。否定只管它
     * 作用的分句/正文，不再整句一票否决：
     * - 内容型句首正文里的别/不要是内容（记一下别
     *   迟到/搜索不要钱的游戏）不算叫停；
     * - 混合指令有肯定分句时不算整句否定（不要打开
     *   微信，打开支付宝 / 打开微信，不要删除文件），
     *   肯定分句照办，被否定那件由模型闸门按分句拦；
     * - 单分句句首否定仍是叫停（不要打开微信）。
     */
    fun isNegated(text: String): Boolean {
        val first = firstSentence(text)
        if (!clauseNegated(first)) return false
        val head = stripPoliteHead(first)
        if (CONTENT_HEADS.any { h ->
                head.startsWith(h) &&
                    clauseNegated(head.removePrefix(h)) &&
                    !clauseNegated(h) }) return false
        val clauses = clausesOf(text)
        if (clauses.size > 1 &&
            clauses.any { !clauseNegated(it) }) return false
        return true
    }

    private fun stripPoliteHead(t: String): String {
        var s = t.trim().trimStart('，', ',', '、', ' ')
        var changed = true
        while (changed) {
            changed = false
            for (p in POLITE_PREFIXES) {
                if (s.startsWith(p)) {
                    s = s.removePrefix(p).trim()
                        .trimStart('，', ',', '、', ' ')
                    changed = true
                }
            }
        }
        return s
    }

    /** 剧本里「画面：」开头的行数（多段剧本判定用）。 */
    fun videoSceneLineCount(text: String): Int =
        text.lines().count {
            val l = it.trim()
            l.startsWith("画面：") || l.startsWith("画面:")
        }

    /**
     * 画面提示词直达判定（2026-12-21 真机：用户粘贴
     * 「画面：二十五岁国风美女…| 角色：…」或「帮我生成\n
     * 长提示词」，原话不含「生成视频」触发词，直达不命中，
     * 落到 MiniMax 模型调 generate_video 又不填 text，
     * 空参兜底还要求原话命中触发词，双重落空报参数没给清）。
     * 认三种形状：①首行「画面：…」；②首行生成/制作视频
     * 且正文含「画面：」行；③「生成+长视觉提示词」（带
     * 竖屏/电影/镜头等视觉词，生成文章/代码等文字活不算）；
     * ④含「| 角色：」的分镜单行。讨论提示词的句子
     * （「这段画面：…怎么改」首行不是画面：）不进，
     * 生成类已免确认直执行，讨论/提问靠本判定与疑问闸门拦。
     */
    fun isVideoScenePrompt(text: String): Boolean {
        val s = stripPoliteHead(text)
        if (s.isEmpty()) return false
        val lines = s.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) return false
        val sceneLines = lines.filter {
            it.startsWith("画面：") || it.startsWith("画面:")
        }
        val sceneBody = sceneLines.joinToString("") {
            it.removePrefix("画面").trim('：', ':', ' ')
        }
        if (sceneLines.isNotEmpty() && sceneBody.length >= 6 &&
            (lines.first().startsWith("画面：") ||
                lines.first().startsWith("画面:") ||
                sceneLines.size >= 2 ||
                listOf("生成视频", "生成一段视频", "生成短视频",
                    "制作视频", "做个视频", "拍个视频")
                    .any { lines.first().startsWith(it) }))
            return true
        // 单行分镜：「…竖屏9:16 | 角色：台词」
        if (s.length >= 30 && ("|" in s || "｜" in s) &&
            cachedRegexDirectRouter1.containsMatchIn(s)) return true
        // 「帮我生成\n二十五岁国风美女…电影柔光竖屏」：
        // 没写视频二字，但正文是长视觉提示词
        if (s.startsWith("生成") && s.length >= 32 &&
            listOf("生成图片", "生成一张", "生成图", "生成文档",
                "生成文章", "生成作文", "生成代码", "生成小说",
                "生成故事", "生成方案", "生成总结", "生成回复",
                "生成表格", "生成歌词", "生成诗歌", "生成标题",
                "生成名字", "生成壁纸", "生成海报", "生成头像",
                "生成一篇", "生成一首", "生成一段文字", "生成一份")
                .none { s.startsWith(it) } &&
            listOf("竖屏", "横屏", "9:16", "16:9", "电影",
                "镜头", "画面", "光影", "汉服", "美女",
                "少女", "场景", "回眸", "转身")
                .any { it in s }) return true
        return false
    }

    /**
     * 自然说法生成直达（用户 2026-12-21：必须说的一板一眼
     * 才能执行很麻烦）。不要求「生成视频/生成图片」固定句式：
     * 「来个国风美女视频」「把这段做成视频」「照这个画面
     * 来一段」「来个国风美女图」「把这段画成图」都直达。
     * 讨论/提问不误触发：首段带怎么/为什么/如何/能不能/
     * 教程/区别/原理/怎么样/吗/？直接不认；否定不认；
     * 看视频/视频会议/来个电话/来个笑话不认（动词+媒体
     * 名词形状才算）。多段剧本走 video_make，单段视频走
     * generate_video，图片走 generate_image。
     */
    fun naturalMediaGenTool(text: String): String? {
        val s = stripPoliteHead(text)
        if (s.isEmpty() || s.length > 2000) return null
        if (isNegated(s)) return null
        // 只看指令头（冒号/换行前、最多 60 字）：正文提示词里
        // 的「怎么/吗」是画面内容，不当讨论拦
        val head = s.substringBefore("\n").substringBefore("：")
            .substringBefore(":").take(60)
        if (isConceptQuestion(head,
                listOf("怎么样", "会议", "通话", "直播",
                    "吗", "？", "?"))) return null
        val videoNoun = "(?:短视频|视频|影片|片子)"
        val imageNoun = "(?:图片|图画|插画|壁纸|海报|头像|照片|图)"
        // 照这个画面来一段/来一张：量词定媒体，没量词默认视频
        Regex("^(?:照着|照|按着|按|根据)" +
            "(?:这个|这段|上面|刚才)?" +
            "(?:画面|描述|提示词|样子)?.{0,4}?" +
            "(?:来|做|拍|生成|画(?!面))(一)?(个|条|段|张|幅)?" +
            "($videoNoun|$imageNoun)?")
            .find(head)?.let { m ->
                val unit = m.groupValues[2]
                val noun = m.groupValues[3]
                return when {
                    noun.isNotEmpty() &&
                        Regex(imageNoun).matches(noun) ->
                        "generate_image"
                    unit in listOf("张", "幅") -> "generate_image"
                    else -> if (videoSceneLineCount(s) >= 2)
                        "video_make" else "generate_video"
                }
            }
        // 把这段/这个…做成视频/画成图
        if (Regex("^把.{0,40}?(?:做成|拍成|生成|弄成|变成)" +
                "(?:一)?(?:个|条|段)?$videoNoun")
                .containsMatchIn(head))
            return if (videoSceneLineCount(s) >= 2)
                "video_make" else "generate_video"
        if (Regex("^把.{0,40}?(?:做成|画成|生成|弄成|变成)" +
                "(?:一)?(?:个|张|幅)?$imageNoun")
                .containsMatchIn(head))
            return "generate_image"
        // 来个国风美女视频 / 整一段猫跳舞视频 / 做个海边日落短视频
        if (Regex("^(?:来|整|做|拍|生成|出|要)" +
                "(?:一)?(?:个|条|段)?.{0,40}?" +
                "(?:的)?$videoNoun(?:吧|啊|呀)?[。！!]?$")
                .matches(head) ||
            Regex("^(?:来|整|做|拍|生成|出|要)" +
                "(?:一)?(?:个|条|段)?.{0,40}?(?:的)?$videoNoun[，,]")
                .containsMatchIn(s.take(80)))
            return "generate_video"
        // 来一段猫跳舞（没说视频二字）：段是视频量词，
        // 文字/相声/音乐类不算
        if (cachedRegexDirectRouter2
                .matches(head) &&
            listOf("文字", "相声", "音乐", "歌", "话", "故事",
                "朗读", "配音").none { it in head })
            return "generate_video"
        // 来个国风美女图 / 整张山水壁纸 / 做个猫头像
        if (Regex("^(?:来|整|做|画|生成|出|要)" +
                "(?:一)?(?:个|张|幅)?.{0,40}?" +
                "(?:的)?$imageNoun(?:吧|啊|呀)?[。！!]?$")
                .matches(head) ||
            Regex("^(?:来|整|做|画|生成|出|要)" +
                "(?:一)?(?:个|张|幅)?.{0,40}?(?:的)?$imageNoun[，,]")
                .containsMatchIn(s.take(80)))
            return "generate_image"
        return null
    }

    // 第二动作词：开应用名/短动作句里出现即多步复合，整句放行模型拆解。
    private val SECOND_ACTION_WORDS = listOf(
        "打开", "开启", "启动", "关闭", "关掉", "删除", "删掉", "发送",
        "发给", "发消息", "发信息", "发短信", "打电话", "看消息",
        "查电量", "查一下", "搜索", "播放", "回复", "上滑", "下滑",
        "刷视频", "刷抖音", "点一下", "截图", "截屏", "拍照", "保存",
        "转账", "付款", "扫码", "生成", "填入", "录入", "清理垃圾",
        "翻译", "导航")
    // 系统入口/开关名不是应用名：各有句首工具，不许开应用候选抢。
    private val SYSTEM_ENTRY_NAMES = setOf(
        "手电筒", "手电", "闪光灯", "闪光", "灯", "wifi", "WiFi", "Wi-Fi",
        "无线网", "无线网络", "无线", "蓝牙", "勿扰", "勿扰模式", "相机",
        "照相机", "相册", "日历", "设置", "系统设置", "WiFi设置",
        "wifi设置", "蓝牙设置", "显示设置", "声音设置", "电池设置",
        "下载目录", "文件管理器", "收藏网址", "限定词", "飞行模式",
        "热点", "定位", "音量", "声音", "亮度", "屏幕亮度", "静音")
    // 短动作工具：句中再出现第二动作即多步；内容型工具正文带动作词是内容。
    private val SHORT_ACTION_TOOLS = setOf(
        "open_app", "flashlight", "wifi_switch", "dnd_bluetooth", "volume",
        "screen_brightness", "media_control", "screenshot_save",
        "open_camera", "open_gallery", "open_calendar", "open_downloads",
        "open_settings", "storage_advice", "delete_files", "move_file",
        "copy_file", "make_directory", "dial", "navigate")
    private val SECOND_CLAUSE_HEADS = listOf(
        "打开", "关闭", "关掉", "开启", "启动", "查", "搜索", "搜一下",
        "删除", "删掉", "发送", "发给", "播放", "暂停", "截图", "截屏",
        "拍照", "生成", "填入", "录入", "上滑", "下滑", "清理", "翻译",
        "导航", "打电话", "下一首", "上一首", "静音", "再")
    // 只读明确查询形状（整句锚定）：问能力/电量/时间；实时外部查询
    // （天气/新闻/股价…）走 RealtimeFacts 判定给 web_search 候选。
    private val CAPABILITY_SHAPES = setOf(
        "你能做什么", "你能干什么", "你会什么", "你会干什么", "你有什么功能",
        "有什么功能", "有哪些功能", "你有什么本事", "有什么本事",
        "能力清单", "工具清单", "工具列表", "功能清单", "有哪些工具",
        "有什么工具", "现在有哪些工具", "现在有什么工具", "列出工具",
        "列出全部工具", "列出所有工具", "查看工具", "详细列一下所有功能")
    private val STATUS_SHAPE = Regex(
        "^(查一下|查查|查|看一下|看看|看)?(现在)?(我的)?(手机)?" +
            "(电量多少|电量还有多少|电量还剩多少|还有多少电量|剩余电量|" +
            "电池电量|还剩多少电|还有多少电|有多少电|电量|查电量|" +
            "存储空间还剩多少|存储还剩多少|剩余存储|可用内存|手机状态|" +
            "系统状态)(吗|呢|啊)?[？?。！!]?$")
    private val DATETIME_SHAPE = Regex(
        "^(现在|今天)?(几点了|几点啦|几点|什么时间|现在时间|今天星期几|" +
            "今天周几|星期几了|星期几|今天几号|几号了|今天日期)" +
            "(吗|呢|啊)?[？?。！!]?$")
    private val WATERMARK_SHAPE = Regex(
        "^(把|去掉|去除|删掉).{0,16}水印(去掉|去除|删掉)?[。！!]?$")

    /** 内容型句首形状：正文里的吗/怎么是内容不是提问。 */
    private fun isContentHeadShape(s: String): Boolean =
        CONTENT_HEADS.any { h -> s.startsWith(h) &&
            CONCEPT_QUESTION_WORDS.none {
                s.removePrefix(h).trimStart(' ', '：', ':').startsWith(it) } }

    /**
     * 直达层疑问窄形状（防本地抢答专用，不拦模型）：
     * 请求式疑问（能不能帮我打开微信）、动作句疑问
     * 尾巴（打开微信行不行/吗）、句首问方式（怎么/
     * 为什么打开微信）不走本地直达，整句交给模型
     * 判断讲解还是直接办；只读明确查询（电量多少吗）
     * 由调用方按 isReadOnlyDirect 放行真查。内容型
     * 句首正文带吗（翻译你好吗）、长文本、画面提示词
     * 不算。RoutePriority 与 route 共用这一判定。
     */
    fun isDirectQuestionShape(t: String): Boolean {
        // 明说帮我办的是请求形不是提问：「能不能帮我
        // 打开微信」照常直达/模型办，不按疑问 defer
        val raw = t.trim()
        if (listOf("能不能帮我", "可不可以帮我", "可以帮我",
                "能帮我", "帮我", "麻烦你", "请你")
                .any { raw.startsWith(it) }) return false
        val s = stripPoliteHead(t).trim()
        if (s.length > 120) return false
        val bare = s.trimEnd('。', '！', '!', ' ', '～', '~')
        if (listOf("行不行", "好不好", "可以吗", "成不成",
                "对不对").any { bare.endsWith(it) })
            return true
        // 好吗/行吗是弱尾巴：内容型句首正文带它（翻译
        // 你好吗/搜索你好吗）是被译/被搜的内容，不是
        // 提问，不 defer；动作句带它（打开微信好吗）
        // 仍是疑问形状交模型
        if (listOf("好吗", "行吗").any { bare.endsWith(it) } &&
            !isContentHeadShape(s))
            return true
        if (listOf("能不能", "可不可以", "能否", "可以帮我", "能帮我",
                "要不要", "是不是", "是否", "会不会")
                .any { s.startsWith(it) }) return true
        if (CONCEPT_HEAD_WORDS.any { w ->
                val at = s.indexOf(w)
                at in 0..8 &&
                    !isContentHeadShape(s) }) return true
        return (bare.endsWith("吗") || bare.endsWith("？") ||
            bare.endsWith("?")) && !isContentHeadShape(s) &&
            !isVideoScenePrompt(t)
    }

    /** 多步复合：短动作句带然后/接着/顺便/分号、第二分句动作头、
     *  或无标点第二动作词，整句放行模型（routeAll 逐段窄直达另算）。 */
    private fun isMultiStepComposite(
        s: String, candidates: List<String>): Boolean {
        if (candidates.none { it in SHORT_ACTION_TOOLS }) return false
        if (listOf("然后", "接着", "顺便", "随后", "之后再")
                .any { it in s }) return true
        if ("；" in s || ";" in s) return true
        val parts = s.split(cachedOptRegexDirectRouter2)
            .map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.size > 1 && parts.drop(1).any { p ->
                SECOND_CLAUSE_HEADS.any { p.startsWith(it) } }) return true
        if (Regex("还有(打开|关闭|关掉|查|搜索|删除|发送|播放|截图|" +
                "拍照|清理|填入|上滑|下滑)").containsMatchIn(s)) return true
        // 整句就是一条句首明确命令（可带一下/吧尾巴）不是
        // 多步：「把手电筒关掉/手电筒打开/把WiFi关掉」的
        // 关掉/打开是本件动词在句尾，第二动作扫描 drop(2)
        // 会把它们误判成第二件，整类开关句首成死条目。
        // 带然后/分号/第二分句的已在上面先判多步，不受影响。
        var core = s.trimEnd('。', '！', '!', ' ')
        var coreChanged = true
        while (coreChanged) {
            coreChanged = false
            for (suf in listOf("一下吧", "一下", "吧", "呢", "啊"))
                if (core.length > suf.length &&
                    core.endsWith(suf)) {
                    core = core.removeSuffix(suf)
                    coreChanged = true
                }
        }
        if (HEAD_TOOLS.any { it.first == core &&
                it.second in candidates }) return false
        // 「把微信打开」单件豁免；虚拟屏前缀里的打开是本件动词先剥
        if (cachedRegexDirectRouter5.matches(s)) return false
        var m = s
        for (vp in listOf("在虚拟屏", "用虚拟屏", "虚拟屏", "在预览屏",
                "用预览屏", "预览屏"))
            if (m.startsWith(vp)) { m = m.removePrefix(vp); break }
        var words = SECOND_ACTION_WORDS
        if (m.startsWith("继续播放") || m.startsWith("暂停播放"))
            words = words - "播放"
        if (m.startsWith("截图保存") || m.startsWith("截屏保存"))
            words = words - "保存"
        return words.any { it in m.drop(2) }
    }

    /**
     * 打开/开启/启动+精确应用名：余下只能是应用名本身（可带一下/
     * 吧/看看等语气尾巴），带第二动作、疑问尾巴、的字从属、标点
     * 分句都放行模型。是否真已装由 open_app 的 match/run 验证。
     */
    private fun isExactOpenAppShape(s: String): Boolean {
        var rest = s
        val vp = listOf("打开虚拟屏里的", "打开虚拟屏里", "打开虚拟屏",
            "打开预览屏里的", "打开预览屏", "在虚拟屏打开", "在预览屏打开",
            "虚拟屏打开", "预览屏打开", "用虚拟屏打开", "用预览屏打开")
            .firstOrNull { rest.startsWith(it) }
        if (vp != null) rest = "打开" + rest.removePrefix(vp)
        val verb = listOf("打开", "开启", "启动")
            .firstOrNull { rest.startsWith(it) } ?: return false
        var name = rest.removePrefix(verb).trim()
            .removePrefix("一下").trim()
        var changed = true
        while (changed) {
            changed = false
            for (suf in listOf("看一下", "看看", "一下", "谢谢", "吧",
                    "呢", "啊", "。", "！", "!"))
                if (name.length > suf.length && name.endsWith(suf)) {
                    name = name.removeSuffix(suf).trim(); changed = true
                }
        }
        if (name.isEmpty() || name.length > 20) return false
        // 「打开了」「开启了」「启动好了」等完成态/语气确认不是应用名，交给模型结合上下文理解
        val statusParticles = setOf("了", "过", "好", "完", "着", "到", "没", "吗", "呢", "吧", "啊", "呀", "啦", "嘛", "哈", "嗯", "哦", "好了", "完了")
        if (name in statusParticles || (name.length == 1 && name.all { it in "了过好完着到没吗呢吧啊呀啦嘛哈嗯哦" })) return false
        if (name.any { it in "，。；：、？?！! " }) return false
        if ("的" in name || name in SYSTEM_ENTRY_NAMES) return false
        if (SECOND_ACTION_WORDS.any { it in name }) return false
        return listOf("行不行", "好不好", "可以吗", "行吗", "成不成",
            "好吗", "吗").none { name.endsWith(it) }
    }

    /**
     * 极窄白名单候选（内容型句首优先）：返回候选 nameEn
     * 列表，调用方再验它真 match 才用，不再全工具扫描。
     * 电脑/提醒这类句首形状特殊，单独认：句首附近带
     * 「电脑」的动作句先给电脑工具族（各工具 match 严
     * 验形状），带时间的提醒句先给提醒（正文里的电量
     * 不许抢）。
     */
    private fun headCandidates(t: String): List<String> {
        val s = stripPoliteHead(t)
        val out = mutableListOf<String>()
        // 提醒：时间/相对时间 + 提醒我/叫我，事项里有什么都不抢
        if (listOf("提醒我", "叫我", "喊我", "叫醒我").any { it in s } &&
            (cachedRegexDirectRouter3
                .containsMatchIn(s) ||
                cachedRegexDirectRouter4.containsMatchIn(s)))
            out += "set_reminder"
        // 电脑动作句：句首附近带电脑（电脑下载/取电脑文件/
        // 启动电脑服务/同步记忆到电脑/让电脑说话…）。候选按
        // PcControlTools 注册顺序全列，新入口（下载/传输/网络/
        // 服务/界面/浏览器/语音/同步）排在状态/剪贴板/快捷控制
        // 前，否则句首优先会让旧工具抢走（测网络被状态抢、
        // 剪贴板图片被剪贴板抢、截屏翻译被截屏抢、重启服务
        // 被重启电脑抢，PcExtraToolsTest 4 方法失败根因）。
        if ("电脑" in s.take(14) ||
            (s.startsWith("把") && "电脑" in s.take(30)))
            out += listOf("pc_type_text", "pc_key", "pc_mouse",
                "pc_window_list", "pc_processes", "pc_kill_process",
                "pc_delete_file", "pc_files", "pc_file_ops",
                "pc_help", "pc_file_transfer", "pc_download",
                "pc_net", "pc_service", "pc_clash", "pc_ui", "pc_browser",
                "pc_voice", "pc_sync",
                "pc_status", "pc_clipboard", "pc_control")
        // 画面提示词直达：多段剧本走视频工坊一条龙，
        // 单段走生成视频，全文作 text 不经模型填参
        // （模型空参是 2026-12-21 反复失败根因）。
        // 明说制作视频的单段也走工坊，不被单段规则抢。
        if (isVideoScenePrompt(t)) {
            if (videoSceneLineCount(t) >= 2 ||
                listOf("制作视频", "视频一条龙", "做个短剧")
                    .any { s.startsWith(it) })
                out += "video_make"
            else out += "generate_video"
        }
        // 自然说法生成：来个…视频/把这段做成视频/照画面来一段
        naturalMediaGenTool(t)?.let { out += it }
        for ((phrase, nameEn) in HEAD_TOOLS) {
            if (s.startsWith(phrase)) { out += nameEn; break }
        }
        // 附图改图句首形状：去掉照片里的水印/把这张照片的
        // 水印去掉，明说视频走视频工具，其余走图片工具
        if (out.isEmpty() && WATERMARK_SHAPE.matches(s))
            out += if ("视频" in s) "remove_video_watermark"
            else "remove_watermark"
        // 只读明确查询：问能力/电量/时间整句锚定，实时
        // 外部查询走 RealtimeFacts 判定（天气/新闻/股价…）
        val bareCap = s.trimEnd('吗', '？', '?', '。', '！',
            '!', '呢', '啊', ' ')
        if (bareCap in CAPABILITY_SHAPES)
            out += "capability_list"
        if (STATUS_SHAPE.matches(s)) out += "system_status"
        if (DATETIME_SHAPE.matches(s)) out += "datetime"
        if (RealtimeFacts.directSearchQuery(s) != null)
            out += "web_search"
        // 打开/开启/启动+精确应用名（余下无第二动作/疑问
        // 尾巴才算，见 isExactOpenAppShape）
        if (isExactOpenAppShape(s)) out += "open_app"
        // 「把微信打开」句式：名字同样验精确，不带第二动作
        if (out.isEmpty()) {
            val ba = cachedRegexDirectRouter5.matchEntire(s)
            val baName = ba?.groupValues?.getOrNull(1)?.trim()
            if (!baName.isNullOrEmpty() &&
                baName !in SYSTEM_ENTRY_NAMES &&
                SECOND_ACTION_WORDS.none { it in baName } &&
                listOf("行不行", "好不好", "可以吗", "行吗",
                    "成不成", "好吗", "吗")
                    .none { baName.endsWith(it) })
                out += "open_app"
        }
        return out.distinct()
    }

    /** 真只读直达：标 SAFE 且无写分支。疑问句放行
     *  这类真查（电量/搜索/时间），RoutePriority 与
     *  本路由共用这一判定，不各写一份漂移。 */
    fun isReadOnlyDirect(tool: Tool): Boolean {
        val t = tool.safe()
        return t.risk == Risk.SAFE &&
            t.nameEn !in QUESTION_WRITE_TOOLS
    }

    fun route(text: String, tools: List<Tool>): Tool? =
        routePrepared(text, prepare(tools))

    /** 可用工具只筛一次：一句话多段直达共用，不每段重扫可用性。 */
    private fun prepare(tools: List<Tool>): List<Tool> =
        tools.mapNotNull { raw ->
            val tool = raw.safe()
            if (tool.available()) tool else null
        }

    private fun routePrepared(text: String,
                              prepared: List<Tool>): Tool? {
        val t = text.trim()
        if (t.isEmpty() || t.length > 2000) return null
        // 首句内否定不直达：「打开微信，不要删除文件」整句直达会
        // 误办被否定的那件，落回模型理解；首句之后的「不要…」
        // 多是粘贴模板的内容约束，不当叫停（见 isNegated）。
        // 「别忘了打开微信」这类例外先摘掉。
        if (isNegated(t)) return null
        // 混合否定（不要打开微信，打开支付宝）是多步复合：
        // 不再规则抽肯定分句抢办，整句放行模型按分句理解，
        // 被否定那件由模型闸门按分句拦。
        if (clausesOf(t).size > 1 &&
            negatedClauses(t).isNotEmpty()) return null
        // 「取消删除…/先不删…」是叫停不是下令：整句不直达，
        // 落回模型理解（取消提醒这类真动作也由模型走工具，
        // 不会被直达反向执行成删除/播放）。「取消静音」是
        // 句首明确命令本身，不在此列，否则 HEAD 条目成死条目。
        val headT = stripPoliteHead(t)
        if ((headT.startsWith("取消") &&
                !headT.startsWith("取消静音")) ||
            headT.startsWith("先不") ||
            headT.startsWith("停止删除") || headT.startsWith("别删"))
            return null
        // 填入/录入类先找已装插件工具真填（见 RecordEntryRouter）：
        // 明确填入形状照办（含「能不能帮我填入…」请求头，
        // 解析层已守否定/疑问/讨论）；疑问尾巴（填入…行不行）
        // 放行模型，不抢答。
        val bareTail = headT.trimEnd('。', '！', '!', ' ',
            '～', '~')
        if (listOf("行不行", "好不好", "可以吗", "行吗",
                "成不成", "好吗", "对不对")
                .none { bareTail.endsWith(it) })
            RecordEntryRouter.route(t, prepared)
                ?.let { return it }
        // 极窄白名单候选逐个验真 match；候选外一律放行
        // 模型，不再全工具子串扫描抢答（上滑抖音/附近有
        // 酒店吗/今天心情不错/关闭省略等都落模型）。
        val candidates = headCandidates(t)
        if (candidates.isEmpty()) return null
        // 多步复合（打开微信发消息给张三/打开手电筒然后
        // 打开微信）整句放行模型拆解，不只办第一件。
        if (isMultiStepComposite(headT, candidates))
            return null
        // 疑问/反问只放行真只读明确查询（电量多少吗/
        // 你有什么功能吗）；动作类疑问尾巴（打开微信行
        // 不行/拍照吗/删除对话旧名吗）放行模型。
        val question = isDirectQuestionShape(t)
        for (nameEn in candidates) {
            // 搜索结果必须回到聊天模型做归纳，而不是把搜索引擎
            // RSS/网页片段原样贴给用户。web_search 只经 Agent
            // 工具循环调用；模型拿到真结果后负责提炼并给来源链接。
            if (nameEn == "web_search") continue
            val tool = prepared.firstOrNull { it.nameEn == nameEn }
                ?: continue
            if (tool.risk == Risk.BLOCK) continue
            if (question && !isReadOnlyDirect(tool)) continue
            if (tool.match(t)) return tool
        }
        return null
    }

    /**
     * 一句话几件直达事（如「查电量，打开微信；再搜索新闻」）：
     * 按标点/然后/接着/顺便切段，每段都真命中直达工具才算多件，
     * 返回 (工具， 该段原话) 逐个执行；有一段没命中就返回空，
     * 调用方退回单工具 route(整句)，不把搜索词/长句误拆。
     * 上限由执行队列封顶并明说，这里不先吞掉。
     */
    fun routeAll(text: String, tools: List<Tool>): List<Pair<Tool, String>> =
        routeAllInternal(text, tools).first

    /** routeAll 里被合并掉的重复件数，调用方在标注里明说。 */
    fun routeAllDuplicateCount(text: String, tools: List<Tool>): Int =
        routeAllInternal(text, tools).second

    // ---- 上下文承接已去规则化（2026-12-24 瘦身）----
    // 「关闭/再来一次/下」这类省略追问不再靠规则从历史
    // 里猜对象合成指令：签名保留兼容调用方，一律返回
    // null/false，整句放行模型靠状态摘要+历史理解承接。
    // 模型是主，规则不抢答；真办时模型调对应工具，
    // 否定叫停（isNegated）与直达防抢答窄形状照常兜底，
    // 疑问本身不拦模型。

    /** 省略开关承接已停用：放行模型理解（见上）。 */
    fun contextualToggleText(text: String,
                             history: List<String>): String? =
        null

    /** 再来一次/继续承接已停用：放行模型理解（见上）。 */
    fun contextualRepeatText(text: String,
                             history: List<String>): String? =
        null

    /** 省略方向追问判定已停用：恒 false 放行模型。 */
    fun isDirectionFollowUp(text: String): Boolean = false

    /** 单字方向承接已停用：放行模型理解（见上）。 */
    fun contextualDirectionText(text: String,
                                history: List<String>): String? =
        null

    private fun routeAllInternal(text: String, tools: List<Tool>):
        Pair<List<Pair<Tool, String>>, Int> {
        val t = text.trim()
        if (t.isEmpty() || t.length > 2000) return emptyList<Pair<Tool, String>>() to 0
        // 画面提示词/多段剧本是整件生成，不按逗号拆成多件
        // （两行剧本曾会被拆成两次 generate_video）
        if (isVideoScenePrompt(t) ||
            naturalMediaGenTool(t) != null)
            return emptyList<Pair<Tool, String>>() to 0
        // 填入类是整件录入，信息里的逗号不是多件事，
        // 不拆段，退回单件 route 真填
        if (RecordEntryRouter.parse(t) != null)
            return emptyList<Pair<Tool, String>>() to 0
        val rawParts = t.split(PART_SPLIT_RE)
            .map { it.trim().trim('，', ',', '、', '；', ';', ' ', '。')
                .removePrefix("再").trim() }
        // 一字短段（如「查电量，删」）不许静默吞掉：有这种段就
        // 整句不走多件直达，退回单件/模型处理并明说
        if (rawParts.any { it.length == 1 })
            return emptyList<Pair<Tool, String>>() to 0
        // 被否定的分句不办也不拖垮整句多件：丢掉它，
        // 肯定分句照常逐个办
        var parts = rawParts.filter {
            it.length >= 2 && !isNegated(it) }
        if (parts.size < 2) {
            // 语音无标点高频组合：只读查询+动作、打开应用
            // +查询，拆两段逐个办；拆不准整句交模型，
            // 不静默丢后件（查电量打开微信曾只查电量）
            val joined = parts.firstOrNull() ?: t
            val splitAt = listOf(
                "查电量", "电量多少", "现在几点", "查时间",
                "看通知", "查天气", "今天天气").firstNotNullOfOrNull {
                q -> if (joined.startsWith(q) &&
                    joined.length > q.length + 1)
                    q.length else null }
                ?: listOf("打开", "开启", "启动")
                    .firstNotNullOfOrNull { v ->
                        if (!joined.startsWith(v)) null
                        else listOf("查电量", "查时间",
                            "看通知", "搜一下", "查一下")
                            .map { joined.indexOf(it) }
                            .firstOrNull { it > v.length }
                    }
            if (splitAt != null && splitAt in 2 until joined.length) {
                parts = listOf(joined.substring(0, splitAt),
                    joined.substring(splitAt))
            }
        }
        if (parts.size < 2) return emptyList<Pair<Tool, String>>() to 0
        val prepared = prepare(tools)
        val hits = parts.map { p ->
            routePrepared(p, prepared)?.let { it to p }
        }
        if (hits.any { it == null })
            return emptyList<Pair<Tool, String>>() to 0
        val all = hits.filterNotNull()
        val distinct = all.distinctBy { it.first.nameEn to it.second }
        if (distinct.size < 2)
            return emptyList<Pair<Tool, String>>() to 0
        return distinct to (all.size - distinct.size)
    }
}

// 第二层（模型挑工具）实现在 ui 层 streamChat：tools 参数 + tool_calls 解析，
// 自动判断模型是否支持、无手动开关，与第一层共用 Tool 接口和确认闸门。
