package com.xlm.aperiolite.tools

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
internal val cachedRegexBuiltinPlugins1 by lazy { Regex("^把.+翻译成(中文|英文|日文|韩文)$") }
internal val cachedRegexBuiltinPlugins2 by lazy { Regex("^把(.+)翻译成(中文|英文|日文|韩文)$") }
internal val cachedRegexBuiltinPlugins3 by lazy { Regex("^(生成|做|来|整|出)(一[张幅个]|张|幅|个)?" +
            "(图片|图画|插画|壁纸|海报|头像|照片|图)") }
internal val cachedRegexBuiltinPlugins4 by lazy { Regex("^(生成|做|来|整|画)(一[张幅个]|张|幅|个)?.+" +
            "(的图片|的图|的壁纸|的插画|的海报|的头像)[啊吧。！!]?$") }
internal val cachedRegexBuiltinPlugins5 by lazy { Regex("^来(一)?个?.{1,30}" +
            "(带|戴|穿|拿着|抱着|站在|坐在|躺在|的图片|的图)") }
internal val cachedRegexBuiltinPlugins6 by lazy { Regex("^(生成|做|拍|来|整|出)(一[条段个]|条|段|个)?" +
            "(短视频|视频|影片|片子)") }
internal val cachedRegexBuiltinPlugins7 by lazy { Regex("^(生成|做|拍|来|整)(一[条段个]|条|段|个)?.+" +
            "(的短视频|的视频|的影片)[啊吧。！!]?$") }
internal val cachedRegexBuiltinPlugins8 by lazy { Regex(
                "^(现在|今天)?(几点了?|几点啦|什么时间|现在时间)" +
                    "[？?。！!]?$") }
internal val cachedRegexBuiltinPlugins9 by lazy { Regex(
                "^(现在)?(我的)?(手机)?(还剩多少电|还有多少电|" +
                    "有多少电|电量还剩多少|电量还有多少|" +
                    "还有多少电量|电量多少|剩余电量|电池电量|" +
                    "存储还剩多少|内存还剩多少)[？?。！!]?$") }
internal val cachedRegexBuiltinPlugins10 by lazy { Regex(
                "^(查一下|查查|看看|看一下|搜一下|搜索)?" +
                    "(新闻|热点新闻|今日新闻|今天的新闻)[？?。！!]?$") }
// 系统开关截断/近似说法（2026-12-23 真机：语音少字
// 「打开手电」没命中手电筒形状，落模型空参报缺内容）：
// 手电/闪光是手电筒/闪光灯的截断，无线是无线网截断，
// 调高/调低与调大/调小同义。形状仍整句锚定，日常话不误触发。
internal val cachedRegexBuiltinPlugins11 by lazy { Regex(
                "^(开灯|关灯|打开灯|关掉灯|把灯打开|把灯关掉|" +
                    "打开手电筒|关闭手电筒|开手电筒|关手电筒|" +
                    "把手电筒(打开|关掉|关闭)|手电筒(打开|关掉|关闭)|" +
                    "(打开|开|关)一下手电筒|打开闪光灯|关闭闪光灯|" +
                    "开闪光灯|关闪光灯|把闪光灯(打开|关掉|关闭)|" +
                    "打开手电|关闭手电|开手电|关手电|" +
                    "把手电(打开|关掉|关闭)|手电(打开|关掉|关闭)|" +
                    "(打开|开|关)一下手电|" +
                    "打开闪光|关闭闪光|开闪光|关闪光|" +
                    "把闪光(打开|关掉|关闭)|闪光(打开|关掉|关闭))" +
                    "(一下吧|吧|一下|啊|呢)?[。！!]?$") }
internal val cachedRegexBuiltinPlugins12 by lazy { Regex(
                "^(把)?(音量|声音)(调大|调小|调高|调低|" +
                    "大一点|小一点|高一点|低一点|大点|小点|" +
                    "调到\\d{1,3}|最大|最小)(吧|一下)?[。！!]?$") }
internal val cachedRegexBuiltinPlugins13 by lazy { Regex(
                "^(打开|关闭|开|关)(一下)?" +
                    "(WiFi|wifi|WIFI|Wi-Fi|wi-fi|无线网|无线网络|无线)" +
                    "(一下吧|吧|一下|啊|呢)?[。！!]?$") }
internal val cachedRegexBuiltinPlugins14 by lazy { Regex(
                "^把(WiFi|wifi|WIFI|Wi-Fi|wi-fi|无线网|无线网络|无线)" +
                    "(打开|关掉|关闭)(吧|一下)?[。！!]?$") }
internal val cachedRegexBuiltinPlugins15 by lazy { Regex(
                "^(打开|关闭|开|关)(一下)?(蓝牙|勿扰|勿扰模式)" +
                    "(一下吧|吧|一下|啊|呢)?[。！!]?$") }
internal val cachedRegexBuiltinPlugins16 by lazy { Regex(
                "^把(蓝牙|勿扰|勿扰模式)(打开|关掉|关闭)" +
                    "(一下吧|吧|一下|啊|呢)?[。！!]?$") }
internal val cachedRegexBuiltinPlugins17 by lazy { Regex(
                "^(把)?(屏幕)?亮度(调大|调小|调高|调低|" +
                    "调到\\d{1,3}|大一点|小一点|高一点|低一点|" +
                    "亮一点|暗一点)(吧|一下)?[。！!]?$") }
internal val cachedRegexBuiltinPlugins18 by lazy { Regex(
                "^(截个屏|截一下屏|截屏|截图|截个图|截屏保存|" +
                    "截图保存|保存截屏)(吧|一下)?[。！!]?$") }
internal val cachedRegexBuiltinPlugins19 by lazy { Regex("^打卡([\\s：:]\\S+|(?!上班|下班|考勤|成功|记录)\\S{1,12}$)") }
internal val cachedRegexBuiltinPlugins20 by lazy { Regex(
                "^(播放|切到|换到|换)?(下一首|上一首)(歌|曲)?" +
                    "(一下吧|吧|一下|啊|呢)?[。！!]?$") }
internal val cachedRegexBuiltinPlugins21 by lazy { Regex("^(暂停音乐|继续播放|播放音乐|暂停播放)" +
                    "(一下吧|吧|一下|啊|呢)?[。！!]?$") }
internal val cachedRegexBuiltinPlugins22 by lazy { Regex(
                "^(打开相机|拍照|我想拍照|帮我拍照|打开照相机)" +
                    "(一下吧|吧|一下|啊|呢)?[。！!]?$") }
internal val cachedRegexBuiltinPlugins23 by lazy { Regex("\\.[a-zA-Z0-9]{2,5}\\b") }
internal val cachedRegexBuiltinPlugins24 by lazy { Regex("^(?:对了[，,]?\\s*)?我(?:不是)?有(.{2,16})吗$") }
internal val cachedRegexBuiltinPlugins25 by lazy { Regex("^把.{0,40}?(?:做成|拍成|画成|生成|弄成|变成)" +
        "(?:一)?(?:个|条|段|张|幅)?" +
        "(?:短视频|视频|影片|片子|图片|图画|插画|壁纸|海报|头像|照片|图)" +
        "[：:，,\\s]*") }
internal val cachedRegexBuiltinPlugins26 by lazy { Regex("^(?:照着|照|按着|按|根据)" +
        "(?:这个|这段|上面|刚才)?(?:画面|描述|提示词|样子)?.{0,4}?" +
        "(?:来|做|拍|生成|画(?!面))(?:一)?(?:个|条|段|张|幅)?" +
        "(?:短视频|视频|影片|片子|图片|图画|插画|壁纸|海报|头像|照片|图)?" +
        "[：:，,\\s]*") }
internal val cachedRegexBuiltinPlugins27 by lazy { Regex("[\\s，。！？、,.!?~～]") }
internal val cachedRegexBuiltinPlugins28 by lazy { Regex("\\(\\d+\\)") }
internal val cachedRegexBuiltinPlugins29 by lazy { Regex(
        "(全部|所有|全都|一起删)[^。！？\\n]{0,12}?(apk|安装包)" +
            "|这\\d+个\\s*apk", RegexOption.IGNORE_CASE) }
internal val cachedRegexBuiltinPlugins30 by lazy { Regex(
            "([A-Za-z][A-Za-z0-9_\\-]*\\.apk)" +
                "(?:\\s*\\(\\d+\\)|\\s*\\(\\*\\)|\\s*带序号" +
                "|\\s*的?副本|\\s*开头)",
            RegexOption.IGNORE_CASE) }
internal val cachedRegexBuiltinPlugins31 by lazy { Regex("[\\w\\-\\u4e00-\\u9fa5]+\\.[a-zA-Z0-9]{2,5}\\b") }
internal val cachedRegexBuiltinPlugins32 by lazy { Regex("(?i)^https?://") }
internal val cachedRegexBuiltinPlugins33 by lazy { Regex("(?i)^www\\.") }
internal val cachedRegexBuiltinPlugins34 by lazy { Regex("[0-9a-fA-F]{16,}") }
internal val cachedRegexBuiltinPlugins35 by lazy { Regex(
        "^@?([A-Za-z0-9][A-Za-z0-9-]{0,38})" +
            "(?:/([A-Za-z0-9_.\\-]{1,100}))?/?$") }
internal val cachedRegexBuiltinPlugins36 by lazy { Regex(
        "@?([A-Za-z0-9][A-Za-z0-9-]{0,38})/([A-Za-z0-9_.\\-]{1,100})") }
internal val cachedRegexBuiltinPlugins37 by lazy { Regex("<[^>]+>") }
internal val cachedRegexBuiltinPlugins38 by lazy { Regex(
                        "<item>.*?<title>(.*?)</title>.*?<link>(.*?)</link>" +
                            "(?:.*?<description>(.*?)</description>)?",
                        setOf(RegexOption.DOT_MATCHES_ALL)) }
internal val cachedRegexBuiltinPlugins39 by lazy { Regex("[\\\\/:*?\"<>|\\s]+") }
internal val cachedRegexBuiltinPlugins40 by lazy { Regex("(\\d{1,3})") }
internal val cachedRegexBuiltinPlugins41 by lazy { Regex("([0-9.]+)\\s*(公里|千米|米|厘米|英寸|斤|公斤|千克|磅|亩|平方米|小时|分钟|摄氏度|华氏度|MB|GB)") }
internal val cachedRegexBuiltinPlugins42 by lazy { Regex("[0-9+]{3,20}") }
internal val cachedRegexBuiltinPlugins43 by lazy { Regex("https?://[^\\s，。）)】》\"']+") }
internal val cachedRegexBuiltinPlugins44 by lazy { Regex("(?is)<script.*?</script>") }
internal val cachedRegexBuiltinPlugins45 by lazy { Regex("(?is)<style.*?</style>") }
internal val cachedRegexBuiltinPlugins46 by lazy { Regex("(?i)<br[^>]*>|</p>|</div>|</li>") }
internal val cachedRegexBuiltinPlugins47 by lazy { Regex(
                        "[\\w\\-\\u4e00-\\u9fa5]+\\.[a-zA-Z0-9]{1,5}\\b") }
internal val cachedRegexBuiltinPlugins48 by lazy { Regex("(\\d{1,2})月(\\d{1,2})日") }
internal val cachedRegexBuiltinPlugins49 by lazy { Regex("(\\d{1,2})[:点](半|\\d{1,2})?") }
internal val cachedRegexBuiltinPlugins50 by lazy { Regex("(-?\\d+(?:\\.\\d+)?)\\s*$") }
internal val cachedRegexBuiltinPlugins51 by lazy { Regex("(-?\\d+(?:\\.\\d+)?)") }
internal val cachedRegexBuiltinPlugins52 by lazy { Regex("(\\d{4})[-年/](\\d{1,2})[-月/](\\d{1,2})") }
internal val cachedRegexBuiltinPlugins53 by lazy { Regex("(\\d{1,2})") }
internal val cachedRegexBuiltinPlugins54 by lazy { Regex("(\\d{1,6})") }
internal val cachedRegexBuiltinPlugins55 by lazy { Regex("(\\d+(?:\\.\\d+)?)") }
internal val cachedRegexBuiltinPlugins56 by lazy { Regex("口令[:：]\\s*(\\S+)\\s+内容[:：]\\s*(.+)",
                        RegexOption.DOT_MATCHES_ALL) }
internal val cachedRegexBuiltinPlugins57 by lazy { Regex("口令[:：]\\s*(\\S+)\\s+密文[:：]\\s*(\\S+)") }
internal val cachedRegexBuiltinPlugins58 by lazy { Regex("(\\d{1,3})\\s*分钟") }
internal val cachedRegexBuiltinPlugins59 by lazy { Regex("(?<=[。！？!?；;])|\\n+") }
internal val cachedRegexBuiltinPlugins60 by lazy { Regex("(\\d{4})[-年/.](\\d{1,2})[-月/.](\\d{1,2})日?") }
internal val cachedRegexBuiltinPlugins61 by lazy { Regex("(\\d{1,4})\\s*天(后|前)") }
internal val cachedRegexBuiltinPlugins62 by lazy { Regex(
                        "还是|或者|或|、|，|,|/|；|;|\\s+") }
internal val cachedRegexBuiltinPlugins63 by lazy { Regex("\\b[0-9a-fA-F]{64}\\b|\\b[0-9a-fA-F]{32}\\b") }
internal val cachedRegexBuiltinPlugins64 by lazy { Regex("\\s") }
internal val cachedRegexBuiltinPlugins65 by lazy { Regex("\\d{10,13}") }
internal val cachedRegexBuiltinPlugins66 by lazy { Regex(
                            "\\d{4}-\\d{1,2}-\\d{1,2}(?:\\s+\\d{1,2}:\\d{2}(?::\\d{2})?)?") }
internal val cachedRegexBuiltinPlugins67 by lazy { Regex("https?://[^\\s，。；、）)]+") }
internal val cachedRegexBuiltinPlugins68 by lazy { Regex(
                            "[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}") }
internal val cachedRegexBuiltinPlugins69 by lazy { Regex("(?<!\\d)1[3-9]\\d{9}(?!\\d)") }
internal val cachedRegexBuiltinPlugins70 by lazy { Regex("#?([0-9a-fA-F]{6})\\b") }
internal val cachedRegexBuiltinPlugins71 by lazy { Regex("(\\d{1,3})\\s*[,，]\\s*(\\d{1,3})\\s*[,，]\\s*(\\d{1,3})") }
internal val cachedRegexBuiltinPlugins72 by lazy { Regex("^[0-9a-fA-F:.]+$") }
internal val cachedRegexBuiltinPlugins73 by lazy { Regex(
                    "([a-zA-Z0-9-]+(?:\\.[a-zA-Z0-9-]+)+)") }
