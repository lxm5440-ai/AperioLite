package com.xlm.aperiolite.core

import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.safe

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexDirectRouter1 by lazy { Regex("角色[：:]") }
private val cachedRegexDirectRouter2 by lazy { Regex("^(?:来|整|做|拍)(?:一)?段.{2,40}$") }
private val cachedRegexDirectRouter3 by lazy { Regex("[0-9零一二两三四五六七八九十]{1,3}\\s*[:：点时]") }
private val cachedRegexDirectRouter4 by lazy { Regex("(分钟|小时|半小时|一刻钟)后") }
private val cachedRegexDirectRouter5 by lazy { Regex("^把.{1,20}(打开|开启|启动)(一下)?[。！!]?$") }

// 2026-12-23 重架构第一步：自 Core.kt 机械搬移（同包，行为不变）。

/**
 * 第一层：直达路由，关键词命中直接走工具，不靠模型，纯聊天模型也能办事。
 * 单个工具 available/match 抛异常只跳过它；返回统一包 SafeTool，
 * 后面确认卡 describe、执行 run 都不会被坏插件拖闪退。
 * 禁止级（BLOCK）只在没有别的可用工具命中时才返回，让界面明说拒绝，
 * 不让一个禁止级插件挡住本来能办的核心工具。
 */
object DirectRouter {
    private val NEGATIVE_WORDS =
        listOf("不要", "别", "不用", "不喜欢", "不想", "禁止", "不许")
    // 这些含否定字但不是禁止办事，先摘掉再判。「别」是
    // 子串匹配，复合词不摘会误伤：「识别一下这张图」
    // 「特别说明，打开微信」「区别在哪」曾被判成叫停，
    // 直达不走、模型调任何工具都被硬闸门拦。「要不要」
    // 是疑问不是不要，摘掉后由疑问守卫接（见 QUESTION_WORDS）。
    // 真禁止仍拦：「别识别错了」摘掉识别后还剩「别」。
    private val NEGATIVE_EXCEPTIONS =
        listOf("不要紧", "别担心", "别忘了", "别忘记", "不用谢",
            "不客气", "别客气", "要不要",
            "特别", "区别", "别人", "告别", "类别", "性别",
            "识别", "别墅", "别致", "分别", "差别", "级别",
            "别名", "派别", "别称", "送别", "久别", "别离",
            "别扭")
    private val PART_SPLIT_RE =
        Regex("[；;。\\n，,、]|然后|接着|顺便|还有")
    // 疑问句式：问能不能/是不是/…吗 是在问，不是在下令。
    // 这类句子只许只读 SAFE 工具直达（查电量/搜索），动作类
    // （打开/拍照/下一首/电脑关机…）落回模型理解，不误执行。
    private val QUESTION_WORDS = listOf(
        "能不能", "可不可以", "是否", "会不会", "是不是",
        "为什么", "为何", "怎么回事", "什么意思", "有什么用",
        "是什么", "要不要", "行不行", "好不好", "对不对")
    // 「怎么/如何」问方式也是疑问（「微信怎么打开」不误
    // 执行），但只看句首附近：正文提示词里的「少女怎么
    // 回眸」是画面内容，整句扫描会误拦生成。句首已是
    // 明确动作（生成/打开…）时后面的怎么多半是内容/追问
    // 细节，不按疑问拦；结尾「怎么办/怎么弄」仍是疑问。
    // 概念疑问基础词表（问原理/方式/教程不是办事指令）：
    // 以前 PcControl/Workflow/BuiltinPlugins/FileOffice/
    // ImageEdit/VideoWatermark/Tools 各写一份近同清单，现收
    // 一处；各工具特有词走 extraWords 传入，判定口径不变。
    private val CONCEPT_QUESTION_WORDS = listOf(
        "怎么", "为什么", "如何", "能不能", "可不可以",
        "是什么", "教程", "区别", "原理")
    private val HOW_WORDS = listOf("怎么", "如何")
    private val HOW_ENDINGS = listOf(
        "怎么办", "怎么弄", "怎么做", "怎么搞", "如何是好")
    private val IMPERATIVE_HEADS = listOf(
        "生成", "制作", "画", "打开", "删除", "删掉", "保存",
        "发送", "翻译", "搜索", "填入", "录入", "登记")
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
        "开灯" to "flashlight", "关灯" to "flashlight",
        "打开WiFi" to "wifi_switch", "关闭WiFi" to "wifi_switch",
        "打开wifi" to "wifi_switch", "关闭wifi" to "wifi_switch",
        "打开Wi-Fi" to "wifi_switch", "关闭Wi-Fi" to "wifi_switch",
        "开WiFi" to "wifi_switch", "关WiFi" to "wifi_switch",
        "把WiFi打开" to "wifi_switch", "把WiFi关掉" to "wifi_switch",
        "打开无线网" to "wifi_switch", "关闭无线网" to "wifi_switch",
        "打开无线" to "wifi_switch", "关闭无线" to "wifi_switch",
        "开无线" to "wifi_switch", "关无线" to "wifi_switch",
        "把无线打开" to "wifi_switch", "把无线关掉" to "wifi_switch",
        "音量调到" to "volume", "音量调大" to "volume",
        "音量调小" to "volume", "音量调高" to "volume",
        "音量调低" to "volume", "声音调大" to "volume",
        "声音调小" to "volume", "声音调高" to "volume",
        "声音调低" to "volume",
        "音量大一点" to "volume",
        "音量小一点" to "volume", "取消静音" to "volume",
        "静音" to "volume",
        "亮度调到" to "screen_brightness",
        "屏幕亮度" to "screen_brightness",
        "打开勿扰" to "dnd_bluetooth", "关闭勿扰" to "dnd_bluetooth",
        "把勿扰打开" to "dnd_bluetooth", "把勿扰关掉" to "dnd_bluetooth",
        "打开蓝牙" to "dnd_bluetooth", "关闭蓝牙" to "dnd_bluetooth",
        "开蓝牙" to "dnd_bluetooth", "关蓝牙" to "dnd_bluetooth",
        "把蓝牙打开" to "dnd_bluetooth", "把蓝牙关掉" to "dnd_bluetooth",
        "亮度调大" to "screen_brightness",
        "亮度调小" to "screen_brightness",
        "亮度调高" to "screen_brightness",
        "亮度调低" to "screen_brightness",
        "亮度亮一点" to "screen_brightness",
        "亮度暗一点" to "screen_brightness",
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
        // 虚拟屏语境开应用（2026-12-23 真机「打开虚拟屏
        // 微信」被当应用名找）：句首先给开应用，应用名解析
        // 剥虚拟屏前缀；光说打开虚拟屏/跑代码时开应用
        // match 不成立，照常落当前屏幕/代码预览短名单。
        "打开虚拟屏" to "open_app",
        "在虚拟屏打开" to "open_app",
        "虚拟屏打开" to "open_app",
        "用虚拟屏打开" to "open_app",
        "暂停音乐" to "media_control", "继续播放" to "media_control",
        "播放音乐" to "media_control", "下一首" to "media_control",
        "上一首" to "media_control",
        "截屏保存" to "screenshot_save", "截图保存" to "screenshot_save",
        "截个屏" to "screenshot_save", "截屏" to "screenshot_save",
        "截图" to "screenshot_save",
        "打开相机" to "open_camera", "拍照" to "open_camera",
        "打开相册" to "open_gallery", "看相册" to "open_gallery",
        "打开日历" to "open_calendar", "看日历" to "open_calendar",
        "打开下载目录" to "open_downloads",
        "打开文件管理器" to "open_downloads",
        "打开WiFi设置" to "open_settings",
        "打开wifi设置" to "open_settings",
        "打开蓝牙设置" to "open_settings",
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

    /**
     * 疑问句式判定（供工作流等复用同一道闸门）。
     * 只看首句：粘贴的模板/剧本正文里「是否…」「能不能…」
     * 是内容，不是用户在问，整篇扫描会误拦动作工具
     * （2026-12-21 视频分镜模板继否定误拦后又被疑问误拦）。
     * 长文本（>120 字）一律不算疑问——真疑问一句话问完，
     * 长的是指令+内容，交给模型理解执行。
     * 首句疑问仍全拦：「能不能打开微信。打开微信」不执行。
     */
    fun isQuestionForm(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty() || t.length > 120) return false
        val idx = t.indexOfFirst { it in "。！？!?；;\n" }
        val first = (if (idx < 0) t else t.substring(0, idx + 1))
            .trimEnd('。', '！', '!', '；', ';', ' ')
        if (first.isEmpty()) return false
        // 请求式疑问是办事不是提问：「能不能帮我打开微信」
        // 「可以把灯关了吗」直接执行；纯信息疑问才拦。
        val request = listOf("能不能帮我", "可不可以帮我",
            "可以帮我", "能帮我", "帮我", "麻烦你", "请你")
            .any { first.startsWith(it) } ||
            (first.startsWith("可以") &&
                listOf("打开", "关闭", "关掉", "关上", "关了",
                    "关一下", "开一下", "开了", "删除", "删掉",
                    "发送", "发给", "生成", "保存", "搜索",
                    "去掉", "去除", "播放", "暂停")
                    .any { it in first })
        if (request) return false
        // 填入没办成的追问同理：「为什么没填进去」「怎么
        // 没接入」是催承接重试，不是问原理。以前只有
        // 「？？接入app」豁免，这类带为什么的追问进模型后
        // 调插件又被疑问硬闸门拦死，承接提示白注入。
        // 只认填入/接入失败形状，短句且不带吗；一般
        // 「为什么没打开微信」仍是疑问不误执行。
        if (first.length <= 24 && "吗" !in first &&
            listOf("为什么没填", "怎么没填", "没填进去",
                "没填入", "为什么没接入", "怎么没接入",
                "没接入", "接入app", "接入应用")
                .any { it in first.lowercase().replace(" ", "") })
            return false
        // 「？？接入app」是上一件没办成的追问，不是疑问句：
        // 问号打头+短句、没问能不能/是不是，不按疑问拦动作
        // （承接重试在界面层 FollowUpLogic 先办）
        if ((first.startsWith("？？") || first.startsWith("??") ||
                first.startsWith("？") || first.startsWith("?")) &&
            first.length <= 24 &&
            listOf("吗", "能不能", "可不可以", "是否", "是不是",
                "为什么").none { it in first }) return false
        if (first.endsWith("吗") || first.endsWith("？") ||
            first.endsWith("?")) return true
        if (QUESTION_WORDS.any { it in first }) return true
        // 问方式：「怎么打开微信」「微信怎么打开」「如何
        // 填入口腔登记」是疑问不误触发；句首已明说动作的
        // （「生成视频少女怎么回眸」）正文怎么是内容不拦。
        if (HOW_ENDINGS.any { first.endsWith(it) }) return true
        for (w in HOW_WORDS) {
            val at = first.indexOf(w)
            if (at in 0..8 &&
                IMPERATIVE_HEADS.none {
                    it in first.substring(0, at) })
                return true
        }
        return false
    }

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
     * 概念疑问判定：整句含基础词表（或调用方特有词）即算
     * 在问原理/方式，不直达误触发。与 [isQuestionForm] 分工：
     * 那道只看首句且认请求式疑问豁免，这道是工具 match 的
     * 粗筛（内容里带「怎么」也拦），口径保持各工具原样。
     */
    fun isConceptQuestion(text: String,
                          extraWords: List<String> = emptyList()):
        Boolean = CONCEPT_QUESTION_WORDS.any { it in text } ||
        extraWords.any { it in text }

    /**
     * 疑问或否定粗筛（原 PcControlTools 私有版，逐词等价）：
     * 概念疑问 + 不要/别/不用/无需 + 首句疑问/否定闸门。
     * 比 [isNegated] 粗（「别担心」也拦）是电脑直达原口径，
     * 不放宽也不收紧，只收一处防词表漂移。
     */
    fun isQuestionOrNegation(text: String): Boolean =
        isConceptQuestion(text,
            listOf("不要", "别", "不用", "无需")) ||
            isQuestionForm(text) || isNegated(text)

    /** 否定判定：只看首句，例外词先摘掉（供工作流/模型闸门复用）。 */
    fun isNegated(text: String): Boolean {
        var s = firstSentence(text)
        for (ex in NEGATIVE_EXCEPTIONS) s = s.replace(ex, "")
        return NEGATIVE_WORDS.any { it in s }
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
        if (isNegated(s) || isQuestionForm(s)) return null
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

    /**
     * 句首已说清的工具（内容型优先）：返回候选 nameEn 列表，
     * 调用方再验它真 match 才用。电脑/提醒这类句首形状特殊，
     * 单独认：带「电脑」开头的动作句先给电脑工具（正文里的
     * 电量/剪贴板等手机 SAFE 子串不许抢），带时间的提醒句
     * 先给提醒（正文里的电量不许抢）。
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
        // 「把微信打开」句式：开应用优先于正文子串
        if (cachedRegexDirectRouter5
                .matches(s) && out.isEmpty()) out += "open_app"
        return out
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
        // 误办被否定的那件，落回模型/自动路由理解；首句之后的
        // 「不要…」多是粘贴模板的内容约束，不当叫停（见 isNegated）。
        // 「别忘了打开微信」这类例外先摘掉。
        if (isNegated(t)) return null
        // 「取消删除…/先不删…」是叫停不是下令：整句不直达，
        // 落回模型理解（取消提醒这类真动作也由模型走工具，
        // 不会被直达反向执行成删除/播放）。
        val headT = stripPoliteHead(t)
        if (headT.startsWith("取消") || headT.startsWith("先不") ||
            headT.startsWith("停止删除") || headT.startsWith("别删"))
            return null
        val question = isQuestionForm(t)
        // 填入/录入类先找已装插件工具真填（见 RecordEntryRouter）：
        // 排在句首/子串扫描前，免得「…登记工具」被能力清单
        // 或找文件之类子串抢走（2026-12-22 真机大病）。
        if (!question) RecordEntryRouter.route(t, prepared)
            ?.let { return it }
        // 句首内容型工具优先于正文 SAFE 子串（见 HEAD_TOOLS）。
        // 疑问句不给动作类句首工具（「拍照吗」不打开相机），
        // 只读句首（搜索/找文件等 SAFE）照常。
        for (nameEn in headCandidates(t)) {
            val tool = prepared.firstOrNull { it.nameEn == nameEn }
                ?: continue
            if (tool.risk == Risk.BLOCK) continue
            if (question && (tool.risk != Risk.SAFE ||
                tool.nameEn in QUESTION_WRITE_TOOLS)) continue
            if (tool.match(t)) return tool
        }
        // 单次扫描定优先级，与旧「SAFE 在前、其余注册顺序」一致：
        // 第一个 SAFE 命中即定，不再扫后面上百个工具；没 SAFE
        // 用第一个非禁止命中；全是禁止才返回禁止让界面明说拒绝。
        // 疑问句只认 SAFE：动作类命中跳过，不误执行。
        var firstNonBlock: Tool? = null
        var firstBlock: Tool? = null
        for (tool in prepared) {
            if (!tool.match(t)) continue
            when (tool.risk) {
                // 疑问句只放行真只读：标 SAFE 但含删除/改设置
                // 分支的工具（删对话/删记忆/改模式等）疑问句
                // 不直达，落回模型（模型层有只读白名单兜底）。
                Risk.SAFE -> if (!question ||
                    tool.nameEn !in QUESTION_WRITE_TOOLS) return tool
                Risk.BLOCK -> if (firstBlock == null) firstBlock = tool
                Risk.CONFIRM -> if (!question &&
                    firstNonBlock == null) firstNonBlock = tool
            }
        }
        return firstNonBlock ?: firstBlock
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

    /**
     * 上下文承接开关（2026-12-21 真机：打开手电筒后只说
     * 「关闭」，AP 反问说清）。只认光秃秃的开关短句
     * （关闭/关了它/关掉/打开/开启/开了它…），从最近几条
     * 对话里找刚提过的可开关对象，合成明确指令真直达；
     * 历史里没有对象就返回 null 落回模型，不猜。否定/
     * 疑问不承接（「别关」是叫停、「关了吗」是提问）。
     * 对象只认有真工具的：手电筒/蓝牙/勿扰/静音。
     */
    fun contextualToggleText(text: String,
                             history: List<String>): String? {
        var s = stripPoliteHead(text).trim()
            .trim('。', '！', '!', '？', '?', '，', ',', ' ', '～', '~')
        if (s.isEmpty() || s.length > 8) return null
        if (isNegated(text) || isQuestionForm(text)) return null
        // 「把它关了/把这个关掉」先剥把字结构
        s = s.removePrefix("把它").removePrefix("把这个")
            .removePrefix("把那个").removePrefix("把")
        val off = s in listOf("关闭", "关掉", "关上", "关了", "关了它",
            "关掉它", "关", "关了吧", "关掉吧", "关闭它", "关一下",
            "关闭这个", "关掉这个", "关这个", "关它", "关闭那个")
        val on = s in listOf("打开", "开启", "开开", "开了", "开了它",
            "打开它", "开启它", "开", "开一下", "打开吧",
            "打开这个", "开启这个", "开这个", "开它", "打开那个")
        if (!off && !on) return null
        // 最近 6 条里从新到旧找对象；当前这句本身不算历史，
        // 调用方传的是发这句之前的记录（或含本句也无妨，
        // 本句不含对象词）
        val subjects = listOf(
            listOf("手电筒", "手电") to "手电筒",
            listOf("蓝牙") to "蓝牙",
            listOf("勿扰") to "勿扰",
            listOf("静音") to "静音")
        for (h in history.takeLast(6).asReversed()) {
            for ((words, name) in subjects) {
                if (words.any { it in h }) {
                    return when {
                        name == "静音" ->
                            if (off) "取消静音" else "静音"
                        off -> "关闭" + name
                        else -> "打开" + name
                    }
                }
            }
        }
        return null
    }

    /** 再来一次/继续承接：取上一条用户指令重做/续做，
     *  不反问句式；否定疑问不承接。 */
    fun contextualRepeatText(text: String,
                             history: List<String>): String? {
        val s = stripPoliteHead(text).trim()
            .trim('。','！','!','？','?','，',',',' ','吧','呀')
        if (s !in listOf("再来一次","再来一遍","再试一次","重来",
                "照刚才再做一次","继续","接着","继续吧","接着来"))
            return null
        if (isNegated(text) || isQuestionForm(text)) return null
        return history.asReversed().firstOrNull {
            it.isNotBlank() && it.trim() != text.trim() &&
            !it.startsWith("【") && it.length in 2..500 }
    }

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
        val parts = rawParts.filter { it.length >= 2 }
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
