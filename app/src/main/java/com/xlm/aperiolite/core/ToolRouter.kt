package com.xlm.aperiolite.core

import com.xlm.aperiolite.data.HostGuard
import com.xlm.aperiolite.data.ModelCapabilities
import com.xlm.aperiolite.data.ModelProfile
import com.xlm.aperiolite.data.ModelRole
import com.xlm.aperiolite.data.ModelRoles
import com.xlm.aperiolite.data.ModelToolSupport
import com.xlm.aperiolite.data.Msg
import com.xlm.aperiolite.data.RoleCandidate
import com.xlm.aperiolite.data.Store
import com.xlm.aperiolite.data.FakeToolCallGuard
import com.xlm.aperiolite.data.chatCompletionsUrl
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.toolCallParts
import com.xlm.aperiolite.tools.toolsJson
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * 自动工具路由：聊天模型说话，专用选工具模型（ScaleDown toolcall）在
 * 后台自动选工具，用户不用手动切换、不用选哪家干哪样。
 *
 * 配对规则（全自动，不加开关）：
 * - 已配配置里有一份只回工具选择的模型（toolcall，有密钥），
 *   且聊天模型是纯聊天（glm-4-flash 这类，实测/判断不支持工具），
 *   就自动配对：每句没命中直达工具的话先问 toolcall 选不选工具，
 *   选了真工具走同一道确认闸门/直达执行，选「不用工具」或路由
 *   没连上就由聊天模型直接答，不假装执行、不堵聊天。
 * - 当前选中的就是 toolcall 时也一样：自动借另一份聊天配置说话，
 *   不用先切回 GLM 才能聊（保存完 toolcall 直接就能用）。
 * - 聊天模型自己支持工具（glm-4.7-flash 等）时不配对、不多发一次
 *   请求，它自己带 tools 就够了；未知模型也先按原路自己试。
 *
 * toolcall 必须带非空 tools 且只回工具选择，所以清单里额外放
 * 一个「不用工具」假工具让它能明确表示这句不用工具；它永远不进
 * 真工具清单、不执行。一句话几件独立的事它可以一次选多个工具，
 * 调用方逐个真执行、结果一起汇总（上限在执行队列里封顶）。
 * 请求不带 stream（toolcall 不支持流式，实测带 stream 直接 400）。
 *
 * 功能绑定（ModelRoles）：用户可把「选工具」绑到任意支持工具的
 * 配置（Claude/Gemini 原生、GLM-4.7 等），绑定了就由它选工具
 * （当前聊天模型自己支持工具也照绑定的走，这是明确选择；
 * 绑的正好是当前模型且它自己能选工具时不配对，免得一句发两次）。
 * 没绑定才走上面的 ScaleDown 自动配对，不自动征用普通聊天模型
 * 逐句选工具花额度。绑定失效（删了/没密钥/纯聊天）明说并退回
 * 自动配对，见 Route.bindingNote / bindingProblem。
 * 选工具请求按路由器自己的协议发：Anthropic/Gemini 原生走
 * 原生通道（x-api-key / x-goog-api-key + tool_choice 强制选），
 * 其余走 OpenAI 兼容；聊天那侧借哪份配置说话由调用方按配置
 * 自己的协议发（主聊天/唤醒窗已接原生），两边协议互不影响。
 */
object AutoToolRouter {

    /** 清单里表示「这句不用工具」的假工具名，选它=直接聊天。 */
    const val NO_TOOL = "no_tool_needed"

    private val SKIP_STRIP_RE = Regex(
        "[\\s，。！？、；：,.!?;:'\"“”‘’~～…·\\-—_()（）\\[\\]【】]")
    private val SKIP_SYMBOL_RE = Regex("[\\p{So}\\p{Sk}]")
    // 情绪状态短句整句锚定（见 shouldSkipRouter）：时间与
    // 我/咱可省、先后都认（「我今天心情不错」同类），程度
    // 词长词在前（不太好先于不好、糟透了先于了尾巴）。
    // 语气尾不含呢/么：疑问闸在前已拦，写了也到不了这里。
    private val MOOD_CHAT_RE = Regex(
        "^(?:(?:今天|最近|现在|刚才|刚刚)?(?:我|咱)?" +
            "|(?:我|咱)(?:今天|最近|现在|刚才|刚刚)?)" +
            "(?:心情|状态|感觉|精神)" +
            "(?:挺好|很好|不错|超好|还行|一般|不太好|不好" +
            "|很差|好差|糟透了|崩了)" +
            "(?:啊|呀|吧|嘛|了|哦)?$")

    /** 一份已配配置（密钥用到时才解密，不在配对判断时反复走 Keystore）。 */
    data class Resolved(val profile: ModelProfile) {
        fun apiKey(store: Store): String = store.profileApiKey(profile.id)
        val label: String get() = profile.model.ifBlank { profile.name }
    }

    data class Route(
        val chat: Resolved, val router: Resolved,
        /** 绑定失效退回自动配对等要明说的话，空=没事。 */
        val bindingNote: String = "",
        /** 路由器是用户绑定的（不是 ScaleDown 自动配对的）。 */
        val routerBound: Boolean = false
    ) {
        fun statusText(): String =
            "自动工具路由：" + chat.label + " 聊天 + " +
                router.label + " 自动选工具（不用切换" +
                (if (routerBound) "，选工具已绑定" else "") + "）" +
                if (bindingNote.isEmpty()) "" else "；" + bindingNote
    }

    sealed class Pick {
        object NoTool : Pick()
        /** 选中的工具（一个或多个）：(工具名, 参数JSON)，顺序即执行顺序。 */
        data class Tools(val calls: List<Pair<String, String>>) : Pick()
        data class Failed(val reason: String) : Pick()
    }

    /**
     * 找自动配对；没有合适的返回 null（走原来的单模型路）。
     * 只看配置形状和有没有密钥，不解密、不发请求，界面每帧调用也便宜。
     */
    fun resolve(store: Store): Route? = resolveFrom(
        store.profiles(), store.currentProfile().id,
        currentVerdict = store.modelToolVerdict(),
        hasKey = { store.profileHasKey(it) },
        boundRouterId = store.modelRoleBindings()[ModelRole.TOOL_PICK])

    /**
     * 选工具绑定的失效明说（没绑/绑定正常返回空串）：配对不成
     * （resolve 返回 null）时界面也能把这句显示出来，不让用户
     * 以为绑定还在生效。配对成了则同一句在 Route.bindingNote 里。
     */
    fun bindingProblem(store: Store): String {
        if (store.modelRoleBindings()[ModelRole.TOOL_PICK]
                .isNullOrBlank()) return ""
        val r = store.resolveModelRole(ModelRole.TOOL_PICK)
        return if (r.source == ModelRoles.Source.BOUND) "" else r.note
    }

    /** 配对纯逻辑（可单测）：见类头规则。currentVerdict 带上学到的
     *  「不支持」，未知模型被接口拒过工具后也能自动配对。
     *  boundRouterId 是用户给选工具绑的配置 id，没绑传 null。 */
    fun resolveFrom(profiles: List<ModelProfile>, currentId: String,
                    currentVerdict: ModelToolSupport.Verdict,
                    hasKey: (String) -> Boolean,
                    boundRouterId: String? = null): Route? {
        val usable = profiles.filter {
            it.model.isNotBlank() && HostGuard.isHttpsUrl(it.baseUrl) &&
                hasKey(it.id)
        }
        if (usable.size < 2) return null
        // 路由器由角色解析定：绑定可用用绑定，失效明说退自动
        // （自动只认选工具专用模型），没绑定直接自动
        val resolution = ModelRoles.resolve(ModelRole.TOOL_PICK,
            profiles.map { candidateOf(it, hasKey) },
            currentId, boundRouterId)
        val routerId = resolution.candidate?.id ?: return null
        val router = usable.firstOrNull { it.id == routerId }
            ?: return null
        val bound = resolution.source == ModelRoles.Source.BOUND
        val chats = usable.filter {
            it.id != router.id && candidateOf(it, hasKey).isChatCandidate
        }
        if (chats.isEmpty()) return null
        // 当前是聊天模型就用它说话；当前是路由器时优先纯聊天模型
        // （glm-4-flash 这类最需要路由补工具），其次任意能聊天的
        // 聊天嘴巴也自动选快：当前慢旗舰时借已有快聊天配置
        val fastChat = ModelRoles.pickFastChat(
            chats.map { candidateOf(it, hasKey) }, currentId)
            ?.let { c -> chats.firstOrNull { it.id == c.id } }
        val chat = fastChat
            ?: chats.firstOrNull { it.id == currentId }
            ?: chats.firstOrNull { toolVerdict(it) ==
                ModelToolSupport.Verdict.UNSUPPORTED }
            ?: chats.first()
        val currentIsRouter = currentId == router.id
        if (currentIsRouter) {
            // 当前选中的就是路由器：toolcall 不能聊天，必须借
            // 聊天模型说话；绑定的普通模型自己能聊也能选工具，
            // 主聊天带 tools 就够了，配对等于一句发两次请求，
            // 不配对（它自己选工具，不降级、不假装路由在跑）
            val routerIsToolOnly = ModelToolSupport
                .isToolOnlyModel(router.baseUrl, router.model)
            if (!routerIsToolOnly &&
                currentVerdict !=
                    ModelToolSupport.Verdict.UNSUPPORTED
            ) return null
        } else if (!bound) {
            // 自动配对：聊天模型自己支持工具就不用路由多此一举；
            // 未知先自己试，只有明确纯聊天才配对。绑定配对不
            // 受此限——用户明确指定了谁选工具，照绑定的走。
            val chatVerdict = if (chat.id == currentId) currentVerdict
                else toolVerdict(chat)
            if (chatVerdict != ModelToolSupport.Verdict.UNSUPPORTED)
                return null
        }
        return Route(Resolved(chat), Resolved(router),
            bindingNote = resolution.note, routerBound = bound)
    }

    private fun candidateOf(
        p: ModelProfile, hasKey: (String) -> Boolean
    ): RoleCandidate = RoleCandidate(p.id, p.name, p.baseUrl,
        p.model, hasKey(p.id), p.caps.chat, p.caps.tools,
        p.caps.vision)

    private fun toolVerdict(p: ModelProfile): ModelToolSupport.Verdict =
        when (p.caps.tools) {
            ModelCapabilities.YES -> ModelToolSupport.Verdict.SUPPORTED
            ModelCapabilities.NO -> ModelToolSupport.Verdict.UNSUPPORTED
            else -> ModelToolSupport.verdict(p.model, null)
        }

    /**
     * 纯逻辑：这句明显只是短问候/感谢/告别时跳过选工具请求，
     * 确认类（好的/可以/行）不跳：上一句提议办事时它正是要
     * 靠上下文选工具的那句，跳过会让聊天模型假报已办。
     * 直接聊天，省一次路由往返。办事、疑问、查实时信息一律不跳
     * （宁可多问一次路由，也不把真请求当闲聊吞掉）。
     * 判断保守：去掉标点空格后整句能被问候/感谢/告别/确认词
     * 逐段拼满才跳；带问号/疑问词/办事词/实时词、或稍长一点
     * 都不跳。调用方：resolve 出配对后先问它，true 就直接聊天。
     */
    /**
     * 单模型路的纯聊天判定：与跳过选工具同一套保守标准
     * （整句只是问候/感谢/告别才算）。命中时请求不带整份
     * tools 清单——上百个工具的说明+参数形状是首字前最大
     * 的一块请求体，问候句带它纯属白等；办事/疑问/实时
     * 信息一律不命中，照常带工具，不把真请求当闲聊吞掉。
     */
    fun pureChatSkipsTools(text: String): Boolean =
        shouldSkipRouter(text)

    fun shouldSkipRouter(text: String): Boolean {
        val t = text.lowercase()
            .replace(SKIP_STRIP_RE, "")
            .replace(SKIP_SYMBOL_RE, "")
        if (t.isEmpty()) return true
        if (t.length > 16) return false
        // 托付确认不跳：上文提议办事时「靠你了」是确认，
        // 不是纯吐槽（吐槽词表含靠/你/了会拼满误判）
        if (t in setOf("靠你了", "交给你了", "拜托了",
                "拜托你了", "就靠你了")) return false
        // 「在吗」只是打招呼确认在不在，不算疑问办事
        if (t in setOf("在吗", "你在吗", "小欧在吗", "在不在")) return true
        // 吐槽/俚语闲聊（2026-12-23 真机：「搞鸡毛」被当
        // 任务找工具、找不到报未执行）：整句就是吐槽词
        // 拼满才算纯聊天，放疑问闸前（「什么鬼」带什么
        // 不是真疑问）；带办事内容拼不满，照常走工具
        var ventRest = t
        var ventHit = false
        while (ventRest.isNotEmpty()) {
            val hit = VENT_TOKENS.firstOrNull {
                ventRest.startsWith(it) } ?: break
            ventHit = true
            ventRest = ventRest.removePrefix(hit)
        }
        if (ventHit && ventRest.isEmpty()) return true
        // 疑问不跳：问句可能要查东西/办事，交给路由判断
        if (listOf("吗", "呢", "么", "什么", "怎么", "为什么", "为啥",
                "谁", "哪", "几", "多少", "何时", "是否", "能不能",
                "可不可以", "有没有", "是不是", "对不对", "好不好",
                "行不行", "?", "？").any { it in t }) return false
        // 办事/实时信息不跳
        if (listOf("帮我", "帮个忙", "帮一下", "帮忙", "请", "打开",
                "关闭", "关掉", "设置", "提醒",
                "闹钟", "查", "搜", "找", "买", "订", "发", "删",
                "记", "写", "画", "生成", "翻译", "播放", "暂停",
                "截图", "导航", "拨", "打电话", "天气", "新闻",
                "几点", "时间", "日期", "价格", "股票", "汇率",
                "路况", "附近", "快递", "比分", "热搜", "下载",
                "上传", "安装", "卸载", "重启", "关机", "付款",
                "转账", "外卖", "打车", "机票", "酒店", "电影",
                "音乐", "视频", "照片", "文件", "应用", "软件")
                .any { it in t }) return false
        // 情绪状态短句（2026-12-24 评测补强）：SKIP_TOKENS
        // 只列了「今天心情不错」等几条固定说法，「最近状态
        // 一般」「我心情不太好」「刚才感觉糟透了」这类同类
        // 形状拼不满会白挂工具清单。严格锚定整句：可选时间
        // +可选我/咱+心情/状态/感觉/精神+程度词+语气尾，
        // 放疑问闸与办事闸之后，带问/带活儿的先被上面拦下，
        // 不误吞真请求；长度再卡 14，稍长就交路由判断。
        if (t.length <= 14 && MOOD_CHAT_RE.matches(t)) return true
        // 感谢开头且短、无办事疑问（上面已排除）：「谢谢你的帮助」也跳
        if (listOf("谢谢", "多谢", "感谢", "thank").any { t.startsWith(it) } &&
            t.length <= 14) return true
        // 整句逐段拼满问候/感谢/告别/确认词才跳，长词优先
        var rest = t
        while (rest.isNotEmpty()) {
            val hit = SKIP_TOKENS.firstOrNull { rest.startsWith(it) }
                ?: return false
            rest = rest.removePrefix(hit)
        }
        return true
    }

    /** 吐槽/俚语闲聊词：整句拼满才算纯聊天（见上）。 */
    private val VENT_TOKENS = listOf(
        "搞鸡毛", "搞什么鬼", "搞什么", "搞毛", "什么鬼",
        "真服了", "服了你", "服了", "无语了", "无语",
        "醉了", "离谱", "扯淡", "胡扯", "瞎搞", "乱搞",
        "我靠", "卧槽", "我去", "靠", "烦死了", "气死了",
        "气死", "笑死了", "笑死", "绝了", "牛逼", "牛批",
        "厉害了", "真行", "好家伙", "我的天", "天哪",
        // 「X死我了」复合吐槽同类（2026-12-24 评测补强）：
        // 只认整句拼满，「气死我了打开微信」拼不满照常办事
        "笑死我了", "笑死我", "气死我了", "气死我",
        "烦死我了", "烦死我", "乐死我了", "乐死我",
        "吓死我了", "吓死我",
        "哎呀", "哎哟", "唉", "呵呵哒", "哈哈哈", "哈哈",
        "你", "啊", "呀", "吧", "了", "呢", "哦", "嘛"
    ).sortedByDescending { it.length }

    private val SKIP_TOKENS = listOf(
        "不好意思", "对不起", "没关系", "不客气", "辛苦了", "辛苦啦",
        "早上好", "上午好", "中午好", "下午好", "晚上好", "夜里好",
        "回头见", "明天见", "下次见", "一会儿见", "待会见",
        "先这样",
        "你好呀", "你好啊", "您好", "你好", "在吗", "在不在",
        "谢谢你", "谢谢", "多谢", "感谢", "晚安", "再见", "拜拜",
        "没事", "抱歉", "哈哈", "呵呵", "嘿嘿", "小欧",
        "今天心情不错", "心情不错", "今天心情很好", "心情很好",
        "今天很开心", "我很开心", "很开心", "今天开心", "开心",
        "今天有点累", "有点累", "好累", "有点困", "困了",
        "aperio", "hello", "goodmorning", "goodafternoon",
        "goodevening", "goodnight", "goodbye", "thankyou",
        "thanks", "seeyou", "bye", "hey", "hi",
        "嗯嗯", "哦哦", "啊啊", "嗯", "哦", "啊",
        "哇", "哎", "啦", "呀", "吧"
    ).sortedByDescending { it.length }

    /**
     * 问选工具模型这句要不要用工具（同步调用，放后台线程）。
     * 失败返回 Failed，调用方降级为直接聊天，不堵、不假装。
     */
    fun pick(store: Store, route: Route, tools: List<Tool>,
             history: List<Msg>, userText: String): Pick {
        val key = runCatching { route.router.apiKey(store).trim() }
            .getOrDefault("")
        if (key.isEmpty()) return Pick.Failed("选工具模型没填密钥")
        val routerProfile = route.router.profile
        if (!HostGuard.requireHttpsForKey(routerProfile.baseUrl, key)) {
            return Pick.Failed(HostGuard.KEY_NOT_SENT_TEXT + "，已直接聊天")
        }
        // 路由器按自己的协议发：绑定 Claude/Gemini 原生配置时
        // 走原生通道（请求体仍是内部 OpenAI 形状，原生层转换
        // tools/tool_choice=required），不再拼 /chat/completions
        // + Bearer 必然失败；中转/ScaleDown 保持兼容路
        val nativeGemini = GeminiNative.isNative(
            routerProfile.baseUrl, key, routerProfile.model)
        val nativeAnthropic = !nativeGemini && AnthropicNative
            .isNative(routerProfile.baseUrl, key, routerProfile.model)
        // 没有可用真工具就别发选工具请求，清单里只剩「不用工具」
        // 假工具时问了也白问，还费一次往返和额度
        // 双层路由：选工具小模型先看本地筛出的候选（上限按
        // 路由器配置能力标签），没把握保留全量 compact 清单
        // 进程重启后同一会话的刚用工具先恢复再选名单
        JustUsedTools.restoreIfNeeded(store.appContext())
        val candidateTools = ModelShortlist.pick(
            (history.takeLast(2).joinToString(" ") { it.text } +
                " " + userText), tools,
            JustUsedTools.keepNames(),
            route.router.profile.caps.effectiveMaxTools()
                .coerceAtLeast(3)).tools
        val compactTools = toolsJson(candidateTools, compact = true)
        if (compactTools.length() == 0) return Pick.NoTool
        val body = runCatching {
            buildRequestBody(route.router.profile.model, candidateTools,
                history, userText, compactTools)
        }.getOrElse {
            return Pick.Failed("选工具请求组装失败，已直接聊天") }
        // 缓存派生 client：与 base 共享连接池/调度器，不每句重建。
        // 整请求上限 12 秒：选工具是小模型短请求，挂在聊天发送
        // 路径上等太久用户感知就是卡死；超时降级直接聊天（调用方
        // 界面明说「正在选工具，最多等 12 秒」），不堵死聊天
        val client = SharedHttp.client(SharedHttp.Timeouts.ROUTER)
        val req = runCatching {
            when {
                nativeGemini -> GeminiNative.request(
                    routerProfile.baseUrl, key, body)
                nativeAnthropic -> AnthropicNative.request(
                    routerProfile.baseUrl, key, body)
                else -> Request.Builder()
                    .url(chatCompletionsUrl(routerProfile.baseUrl))
                    .header("Authorization", "Bearer " + key)
                    .post(body.toString()
                        .toRequestBody("application/json".toMediaType()))
                    .build()
            }
        }.getOrElse {
            return Pick.Failed("选工具地址不对，已直接聊天") }
        val call = client.newCall(req)
        // 点停止立刻取消选工具请求，不等 12 秒超时白费额度；
        // 结果本来也会被代次检查丢弃，取消只是真停下来
        val unregisterStop = Stop.addListener {
            runCatching { call.cancel() }.onFailure { AppLog.swallowed("ToolRouter", it) }
        }
        return try {
            call.execute().use { r ->
                if (!r.isSuccessful) {
                    val detail = runCatching {
                        SharedHttp.limitedTruncate(r, 4096)
                    }.getOrDefault("")
                    Pick.Failed("选工具模型返回失败（" + r.code + "）" +
                        if (detail.isBlank()) "" else "，已直接聊天")
                } else {
                    val raw = SharedHttp.limited(r, 512L * 1024)
                        ?: return Pick.Failed("选工具模型返回太大，已直接聊天")
                    if (nativeGemini || nativeAnthropic)
                        parseNativePick(raw, nativeAnthropic)
                    else parsePick(raw)
                }
            }
        } catch (_: Exception) {
            Pick.Failed("连不上选工具模型，已直接聊天")
        } finally {
            unregisterStop()
        }
    }

    /**
     * 重叠工具消歧（公开最佳实践：工具说明写清何时用/
     * 何时不用、重叠的要消歧，否则模型在近义工具间乱选）。
     * 各工具自己的说明在别处维护、长短不一，这里只在
     * 一组近义工具**同场出现**时给每个追加一句边界，
     * 单独出现不加、不白占上下文。追加在说明之后：
     * compact 清单封顶长度小模型看得完，主模型全量
     * 清单不截断原说明（见 applyDisambiguation）。
     */
    private val DISAMBIGUATION: List<Pair<Set<String>,
        Map<String, String>>> = listOf(
        setOf("remove_watermark", "remove_video_watermark",
            "image_text") to mapOf(
            "remove_watermark" to "只去图片水印；视频去水印不用它",
            "remove_video_watermark" to "只去视频水印；图片不用它",
            "image_text" to "给图片加文字/加水印，不是去水印"),
        setOf("screen", "screenshot_save", "app_operate") to mapOf(
            "screen" to "看当前屏幕内容，不保存截图、不点击",
            "screenshot_save" to "把截图保存成文件，不读屏幕内容",
            "app_operate" to "在应用界面里点击/填写，不只是看屏幕"),
        setOf("open_app", "app_operate", "check_app") to mapOf(
            "open_app" to "启动/打开一个应用",
            "app_operate" to "应用已打开后在里面操作",
            "check_app" to "只查应用装没装，不打开"),
        setOf("find_file", "read_file", "list_files",
            "write_file", "delete_files") to mapOf(
            "find_file" to "找文件在哪，不读内容",
            "read_file" to "读已知文件的内容",
            "list_files" to "列某个目录里有什么",
            "write_file" to "新建/保存文件内容",
            "delete_files" to "删除文件；只是找/读不用它"),
        setOf("web_search", "browser_open", "read_url") to mapOf(
            "web_search" to "联网搜索关键词/实时信息（天气新闻股价汇率比分路况）找信息",
            "browser_open" to "打开一个具体网址/网页",
            "read_url" to "读取一个已知链接的内容"),
        setOf("ledger", "todo_list", "quick_note",
            "set_reminder") to mapOf(
            "ledger" to "记收支金额，不是待办/笔记",
            "todo_list" to "记要做的事，不带到点提醒",
            "quick_note" to "随手记一段文字备忘",
            "set_reminder" to "到某个时间提醒用户"),
        setOf("generate_image", "image_filter", "image_crop",
            "image_rotate") to mapOf(
            "generate_image" to "从无到有生成新图片",
            "image_filter" to "改已有图片的滤镜/亮度/美颜",
            "image_crop" to "裁剪已有图片/去贴纸",
            "image_rotate" to "旋转/翻转已有图片"),
        setOf("clipboard_read", "clipboard_write") to mapOf(
            "clipboard_read" to "读剪贴板里已复制的内容",
            "clipboard_write" to "把文字复制进剪贴板"),
        setOf("bluetooth_manage", "bluetooth_devices",
            "dnd_bluetooth") to mapOf(
            "bluetooth_manage" to "扫描/连接/配对蓝牙设备",
            "bluetooth_devices" to "只列已配对设备",
            "dnd_bluetooth" to "勿扰/蓝牙开关切换"),
        setOf("volume", "media_control", "read_aloud") to mapOf(
            "volume" to "调系统音量大小/静音",
            "media_control" to "播放/暂停/切歌",
            "read_aloud" to "把文字朗读出来"))

    /** 给同场的近义工具说明追加消歧句（原地改这份清单；
     *  清单是每次请求现组的，不污染原工具）。主模型全量
     *  清单（toolsJson 非 compact）与选工具小模型 compact
     *  清单共用这一处注入：[descCap] 只封 compact 的短
     *  说明，全量说明不截断、只在尾巴追加消歧句，免得
     *  主模型看到的工具说明被砍掉后半截。重复调用幂等
     *  （已带【消歧】的不再追加）。 */
    internal fun applyDisambiguation(toolsArr: JSONArray,
                                     descCap: Int? = 280) {
        val present = mutableSetOf<String>()
        for (i in 0 until toolsArr.length()) {
            val fn = toolsArr.optJSONObject(i)
                ?.optJSONObject("function") ?: continue
            present += fn.optString("name")
        }
        if (present.size < 2) return
        for (i in 0 until toolsArr.length()) {
            val fn = toolsArr.optJSONObject(i)
                ?.optJSONObject("function") ?: continue
            val name = fn.optString("name")
            val notes = DISAMBIGUATION
                .filter { (group, _) ->
                    name in group &&
                        group.count { it in present } >= 2
                }.mapNotNull { it.second[name] }.distinct()
            if (notes.isEmpty()) continue
            val desc = fn.optString("description")
            if ("【消歧】" in desc) continue
            val merged = desc + "【消歧】" +
                notes.joinToString("；")
            fn.put("description",
                if (descCap == null) merged
                else merged.take(descCap))
        }
    }

    /** 历史每句截断保头尾：长回复的结论/提问常在结尾，
     *  只留开头会把「刚才那个」指代的对象截掉。 */
    internal fun headTail(text: String, max: Int = 500): String =
        if (text.length <= max) text
        else text.take(320) + "…（中间省略）…" +
            text.takeLast(max - 340)

    /** 路由请求体：真工具清单 +「不用工具」假工具，强制选工具，不带 stream。 */
    fun buildRequestBody(routerModel: String, tools: List<Tool>,
                         history: List<Msg>, userText: String): JSONObject =
        buildRequestBody(routerModel, tools, history, userText,
            compactToolsJson(tools))

    private fun buildRequestBody(routerModel: String, tools: List<Tool>,
                                 history: List<Msg>, userText: String,
                                 compactTools: JSONArray): JSONObject {
        val arr = JSONArray()
        arr.put(JSONObject().put("role", "system").put("content",
            "你是工具路由器，只负责为用户这句话选最合适的工具，" +
                "不回答问题本身。需要查实时信息、操作手机、打开应用、" +
                "设提醒、记账、搜索、生成图片视频等办事请求，选对应工具；" +
                "天气/新闻/股价/汇率/比分/路况/热搜选 web_search" +
                "（天气没有单独工具），电量/存储选 system_status，" +
                "时间日期选 datetime，这类实时句不许选不用工具；" +
                "一句话里有几件互相独立的事，就一次选几个工具" +
                "（最多 8 个），每件一件，不要只选第一件；" +
                "只有一件事就只选一个。" +
                "参数按工具说明填，text/query/input 类参数填结合" +
                "上下文补全后的完整指令：指代换成真对象（如把" +
                "「保存这个」补成保存上一条内容为文件名），" +
                "不完整指令也要理解执行，不要反问句式；" +
                "关键数字和名字不许改，内容正文保持原文。" +
                // 状态摘要状态行（至多 1 行）：短句「关闭/
                // 再来一次/上」靠它+历史理解指代选对工具；
                // 原则行不带（与选工具职责冲突）
                DeviceStateSummary.current(
                    includeForeground = false,
                    includePrinciple = false).let {
                    if (it.isBlank()) "" else
                        it + "。短句结合这份状态和最近对话" +
                            "理解指代再选工具；" } +
                "工具说明里【消歧】写了不用它的情形就不要选它，" +
                "在近义工具里按消歧选最对口的那个；" +
                "参数缺一两个细节也先选工具、把已知的填上，" +
                "不要因为缺细节就选不用工具。" +
                "闲聊、打招呼、知识问答、写作翻译解释、观点讨论、" +
                "问原理，或现有工具办不了的事，选 " + NO_TOOL + "，" +
                "表示直接用聊天模型回答。拿不准但像办事就选最接近的工具，只有明显闲聊/讨论才选 " + NO_TOOL +
                "，不要乱选工具。"))
        // 带最近几句上下文，方便理解「刚才那个」「再来一次」这类指代；
        // 每句截断，路由请求保持小、快
        var lastHistKey = ""
        history.takeLast(6).forEach { m ->
            if (m.text.isBlank() ||
                m.role !in listOf("user", "assistant")) return@forEach
            // 连着重复的同一句只带一次，不白占路由上下文
            val histKey = m.role + "\u0000" + m.text
            if (histKey == lastHistKey) return@forEach
            lastHistKey = histKey
            // 历史同样清洗：旧假调用/直达标注喂给选工具模型，
            // 它会照着再选/误判已办过
            val clean = if (m.role == "assistant")
                FakeToolCallGuard.sanitizeAssistantHistory(m.text)
            else m.text
            if (clean.isBlank()) return@forEach
            arr.put(JSONObject().put("role", m.role)
                .put("content", headTail(clean)))
        }
        arr.put(JSONObject().put("role", "user").put("content", userText))
        applyDisambiguation(compactTools)
        val toolArr = compactTools
        toolArr.put(JSONObject().put("type", "function").put("function",
            JSONObject().put("name", NO_TOOL)
                .put("description",
                    "不需要任何工具：闲聊、打招呼、知识问答、写作翻译" +
                        "解释、观点讨论，或现有工具办不了的事。" +
                        "选它表示直接用聊天模型回答，不执行任何操作。")
                .put("parameters", JSONObject().put("type", "object")
                    .put("properties", JSONObject().put("reason",
                        JSONObject().put("type", "string")
                            .put("description", "为什么不用工具，一句话")))
                    .put("required", JSONArray()))))
        return JSONObject().put("model", routerModel)
            .put("messages", arr)
            .put("tools", toolArr)
            .put("tool_choice", "required")
            .put("stream", false)
            .put("max_tokens", 1024)
    }

    /**
     * 给选工具小模型的瘦身清单：全量 70 个工具的完整 schema 太大，
     * 路由请求慢、还容易选偏。保留名字/一句话说明/参数形状，
     * 去掉参数里的长说明文字；真执行仍走原工具，不受影响。
     */
    fun compactToolsJson(tools: List<Tool>): JSONArray =
        toolsJson(tools, compact = true)

    /**
     * 解析选工具模型的整段 JSON 回复。认不出/选了不用工具都按
     * NoTool 处理（直接聊天），绝不把解析失败冒充成已执行。
     * arguments 可能是 JSON 字符串，也可能是直接的对象，两种都认。
     * 一次选多个工具就全收下逐个执行，以前只取第一个、其余丢掉。
     */
    fun parsePick(raw: String): Pick {
        val message = runCatching {
            JSONObject(raw).getJSONArray("choices")
                .getJSONObject(0).getJSONObject("message")
        }.getOrNull() ?: return Pick.Failed("选工具模型返回看不懂，已直接聊天")
        val arr = message.optJSONArray("tool_calls")
            ?: return Pick.NoTool
        val calls = mutableListOf<Pair<String, String>>()
        for (i in 0 until arr.length()) {
            val (name, argsRaw) = arr.optJSONObject(i).toolCallParts()
            if (name.isEmpty() || name == NO_TOOL) continue
            // 同一工具同参数重复选只执行一次（模型复读
            // 不是两件事）；同工具不同参数是真多件，保留
            val call = name to argsRaw.ifBlank { "{}" }
            if (call !in calls) calls += call
            // 解析层先封顶防异常回复撑爆；执行队列还有更小的上限并明说
            if (calls.size >= 32) break
        }
        if (calls.isEmpty()) return Pick.NoTool
        return Pick.Tools(calls)
    }

    /**
     * 解析原生通道（Anthropic tool_use / Gemini functionCall）的
     * 选工具回复，口径与 [parsePick] 一致：选了真工具全收下，
     * 选「不用工具」或只回文字按 NoTool 直接聊天；截断/拦截/
     * 接口错误按 Failed 明说降级，半截调用绝不执行（原生层
     * parseResponse 已把截断的调用清掉并给出 error）。
     */
    fun parseNativePick(raw: String, anthropic: Boolean): Pick {
        val json = runCatching { JSONObject(raw) }.getOrNull()
            ?: return Pick.Failed("选工具模型返回看不懂，已直接聊天")
        val calls: List<Pair<String, String>>
        val error: String
        if (anthropic) {
            val p = AnthropicNative.parseResponse(json)
            calls = p.calls.map { it.name to it.argsJson }
            error = p.error
        } else {
            val p = GeminiNative.parseResponse(json)
            calls = p.calls.map { it.name to it.argsJson }
            error = p.error
        }
        val real = calls.filter {
            it.first.isNotEmpty() && it.first != NO_TOOL
        }.map { it.first to it.second.ifBlank { "{}" } }
            .distinct().take(32)
        if (real.isNotEmpty()) return Pick.Tools(real)
        if (error.isNotBlank())
            return Pick.Failed(error + "，已直接聊天")
        return Pick.NoTool
    }
}
