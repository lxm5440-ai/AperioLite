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
import com.xlm.aperiolite.tools.ToolLoopEntry
import com.xlm.aperiolite.tools.planToolQueueFallback
import com.xlm.aperiolite.tools.toolCallParts
import com.xlm.aperiolite.tools.toolLoopLedgerHistory
import com.xlm.aperiolite.tools.toolQueueItemsFromCalls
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
    /** 实测工具上限必须原样遵守；只有未测时才用保守默认预算。 */
    internal fun candidateBudget(caps: ModelCapabilities): Int =
        if (caps.maxTools > 0) caps.effectiveMaxTools()
            .coerceAtMost(ModelShortlist.MAX_PICKED)
        else maxOf(ModelShortlist.DEFAULT_PICK_LIMIT,
            caps.effectiveMaxTools()).coerceAtMost(ModelShortlist.MAX_PICKED)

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
     * 这句要不要跳过选工具模型：恒不跳（2026-12-24 用户
     * 定死工具/规则不许限制模型发挥）。原整套寒暄/感谢/
     * 吐槽/情绪词表判定「纯闲聊不问选工具、不挂工具」，
     * 是规则替模型决定这句配不配用工具——寒暄后紧跟的
     * 指代、吐槽里藏的真请求都被吞过。现每句都交选工具
     * 模型自己判断选工具还是选「不用工具」，主模型路同理
     * 恒挂短名单（ModelShortlist.shouldExposeTools）。
     * 代价：寒暄句多一次选工具往返/请求体变大，用户已
     * 明确选模型自由优先。签名保留兼容调用方。
     */
    fun pureChatSkipsTools(text: String): Boolean = false

    fun shouldSkipRouter(text: String): Boolean = false

    /**
     * 补回被调用方 dropLast 误删的账本尾巴：底部窗
     * 自动路由 history 末尾是账本最新一轮、不是用户
     * 句，history.dropLast(1) 删的正是最新账本，选
     * 工具模型看不到刚办完什么。按入口账本对账：
     * history 里的 tool 条目是本入口账本前缀时，把
     * 缺的尾巴补回；对不上不猜、不串别的入口账。
     */
    internal fun mergeLedgerHistory(
        history: List<Msg>,
        ledger: List<Pair<String, String>>
    ): List<Msg> {
        if (ledger.isEmpty()) return history
        val present = history.filter { it.role == "tool" }
            .map { it.text }
        val ledgerTexts = ledger.map { it.second }
        if (present.size > ledgerTexts.size ||
            ledgerTexts.take(present.size) != present)
            return history
        val missing = ledger.drop(present.size)
        if (missing.isEmpty()) return history
        return history + missing.map { Msg(it.first, it.second) }
    }

    /**
     * 问选工具模型这句要不要用工具（同步调用，放后台线程）。
     * 失败返回 Failed，调用方降级为直接聊天，不堵、不假装。
     * 选出的工具全部回退（编造/误调、没一件能真执行）
     * 不是终局：带观察再问一次选工具模型换工具/选
     * 不用工具，以前底部窗自动路由全回退直接聊天答、
     * 没机会换工具。再全回退是同一观察无进展，刹车
     * 降级聊天明说不冒充已执行（不设轮数顶，只刹
     * 无进展空转）。
     */
    fun pick(store: Store, route: Route, tools: List<Tool>,
             history: List<Msg>, userText: String,
             entry: ToolLoopEntry = ToolLoopEntry.WAKE): Pick {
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
        val providerRoute = AICore.route(
            routerProfile.baseUrl, key, routerProfile.model)
        val nativeGemini = providerRoute.provider == AICore.Provider.GEMINI_NATIVE
        val nativeAnthropic = providerRoute.provider == AICore.Provider.ANTHROPIC_NATIVE
        // 没有可用真工具就别发选工具请求，清单里只剩「不用工具」
        // 假工具时问了也白问，还费一次往返和额度
        // 双层路由：选工具小模型先看本地筛出的候选（上限按
        // 路由器配置能力标签），没把握保留全量 compact 清单
        // 进程重启后同一会话的刚用工具先恢复再选名单
        JustUsedTools.restoreIfNeeded(store.appContext())
        // 候选预算：选工具模型是专职选工具的，候选太少
        // 关键词漏捞就选不到真工具。未实测上限时下限给
        // 32（原按默认标签 12/16，漏召回明显）；实测过
        // 上限（maxTools>0）尊重实测，接口真带不了硬塞
        // 只会整轮失败，那是能力事实不是规则限制。
        // 吐槽/催促/质疑/叫停直接不选工具，避免进执行队列前还白跑一轮选工具模型
        if (FollowUpLogic.isNoRetryComplaint(userText)) {
            return Pick.NoTool
        }
        val caps = route.router.profile.caps
        val candidateLimit = candidateBudget(caps)
        if (candidateLimit <= 0) {
            return Pick.Failed("选工具模型未启用工具调用能力，已直接聊天")
        }
        val mergedHistory = mergeLedgerHistory(
            history, toolLoopLedgerHistory(entry))
        fun attempt(attemptHistory: List<Msg>): Pick {
            val candidateTools = ModelShortlist.pick(
                ConversationContinuity.routingQuery(
                    attemptHistory, userText), tools,
                JustUsedTools.keepNames(),
                candidateLimit).tools
            val compactTools = toolsJson(candidateTools, compact = true)
            if (compactTools.length() == 0) return Pick.NoTool
            val body = runCatching {
                buildRequestBody(route.router.profile.model, candidateTools,
                    attemptHistory, userText, compactTools)
            }.getOrElse {
                return Pick.Failed("选工具请求组装失败，已直接聊天") }
            // 缓存派生 client：与 base 共享连接池/调度器，不每句重建。
            // 整请求上限 12 秒：选工具是小模型短请求，挂在聊天发送
            // 路径上等太久用户感知就是卡死；超时降级直接聊天（调用方
            // 界面明说「正在选工具，最多等 12 秒」），不堵死聊天
            val client = SharedHttp.client(SharedHttp.Timeouts.ROUTER)
            val req = runCatching {
                AICore.request(routerProfile.baseUrl, key, body)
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
        var attemptHistory = mergedHistory
        var fallbackWarned = false
        while (true) {
            val picked = attempt(attemptHistory)
            if (picked !is Pick.Tools) return picked
            val fallbackPlan = planToolQueueFallback(
                toolQueueItemsFromCalls(
                    tools, picked.calls, userText))
            if (!fallbackPlan.allFallback) return picked
            // 全回退不是终局：带观察再选一次换工具；
            // 再全回退同一观察无进展，刹车降级聊天
            if (fallbackWarned) {
                AppLog.log("ToolRouter",
                    "选工具两次全回退无进展，降级聊天")
                return Pick.NoTool
            }
            fallbackWarned = true
            AppLog.log("ToolRouter",
                "选工具全回退，带观察再选一次换工具")
            attemptHistory = attemptHistory + Msg(
                "assistant", "【工具观察】" +
                    fallbackPlan.observation)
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
            "web_search" to "联网搜索关键词/实时信息",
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
                                     descCap: Int? = 600) {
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
            "你是工具路由器，只负责为用户这句话选最稳最快的执行路径，" +
                "不回答问题本身。每次决策严格按三步：" +
                "①先盘点自己当前有什么工具、连接器和设备状态，绝不忽略已接好的直达工具，也不盲调未配对能力；" +
                "②选最短最稳路径：专用API/直达工具 > 搜索 > 浏览器操作（能直接查接口就绝不绕道开网页或乱扫本地目录）；" +
                "③上下文能推断出目标和参数就直接补全一步到位，少反问多推进。" +
                "需要查实时信息、操作手机、打开应用、设提醒、记账、搜索、生成图片视频等办事请求，通常选对应工具；" +
                "用户查 GitHub 仓库里有没有某文件/目录/是否上传成功时，优先选 github_list_contents（不要去扫手机本地目录，也不要先开浏览器）；" +
                "用户查 GitHub Actions 构建/编译成功没、最近运行记录时，优先选 github_list_actions；" +
                "用户没明确说「电脑」时，绝不要把「结束语音/停止语音/通话」路由到 pc_voice；" +
                "用户问 GitHub 今日/本周热门项目时优先选 github_trending（官方 Trending 榜，" +
                "直接给项目名、用途和仓库链接）；" +
                "天气/新闻/股价/汇率/比分/路况/热搜，以及用户要求搜索" +
                "项目/资料/教程/产品/资料对比时，优先选 web_search；" +
                "只有用户明确要求打开某个网址、进入网站或操作网页时才选 browser_open，" +
                "不要把「帮我搜/查找/搜集」误判成打开网页；" +
                "web_search 的结果必须交回聊天模型归纳成简短答案，不能原样复制搜索片段；" +
                "只从当前提供的工具清单里选，绝不假设清单外未启用的工具；" +
                "电量/存储选 system_status，" +
                "时间日期选 datetime，这类实时信息靠工具查才准，" +
                "不要凭记忆编；" +
                "一句话里有几件互相独立的事，就一次选几个工具" +
                "，每件一件，不要只选第一件；" +
                "只有一件事就只选一个。" +
                "参数按工具说明填，text/query/input 类参数填结合" +
                "上下文补全后的完整指令：指代换成真对象（如把" +
                "「保存这个」补成保存上一条内容为文件名），" +
                "不完整指令也要理解执行，不要反问句式；" +
                "关键数字和名字不许改，内容正文保持原文。" +
                // 状态摘要状态行（至多 1 行）：短句「关闭/
                // 再来一次/上」靠它+历史理解指代选对工具；
                // 原则行不带（与选工具职责冲突）
                ContextFactEngine.buildCoreBlock(userText).let {
                    if (it.isBlank()) "" else it + " "
                } +
                DeviceStateSummary.current(
                    includeForeground = false,
                    includePrinciple = false).let {
                    if (it.isBlank()) "" else
                        it + "。短句结合这份状态和最近对话" +
                            "理解指代再选工具；" } +
                "工具说明里【消歧】写了各工具的边界，在近义" +
                "工具里按消歧选最对口的那个；" +
                "参数缺一两个细节也可以先选工具、把已知的填上，" +
                "缺细节本身不是放弃办事的理由。" +
                "闲聊、打招呼、知识问答、写作翻译解释、观点讨论、" +
                "问原理，或现有工具办不了的事，可以选 " + NO_TOOL + "，" +
                "表示直接用聊天模型回答；寒暄里藏着办事意图、" +
                "或拿不准时，选最接近的工具或选 " + NO_TOOL +
                " 都由你判断，不要为了选而选、也不要怕选。"))
        // 带最近几句上下文，方便理解「刚才那个」「再来一次」这类指代；
        // 每句截断，路由请求保持小、快。本句 userText
        // 末尾统一补：history 里账本前那份同文用户句
        // 是重复（底部窗 history=旧对话+本句+账本），
        // 去掉它账本才排在本句前面、顺序不乱；旧对话
        // 里同文的历史句不删（后面跟的不是账本）。
        val effectiveHistory = run {
            val idx = history.indexOfLast {
                it.role == "user" && it.text == userText }
            if (idx < 0) history
            else {
                val tail = history.drop(idx + 1)
                if (tail.all { it.role == "tool" ||
                        it.text.startsWith("【工具观察】") })
                    history.filterIndexed { i, _ -> i != idx }
                else history
            }
        }
        var lastHistKey = ""
        effectiveHistory.takeLast(18).forEach { m ->
            if (m.text.isBlank() ||
                m.role !in listOf("user", "assistant", "tool"))
                return@forEach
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
            // agent loop 的工具观察整段给选工具模型看
            // （截 800 字会把结果中间砍掉，它只能瞎选）；
            // 普通历史仍截 800 保持路由请求小而快。
            // 账本 role=tool 没 tool_call_id，兼容层会 400：
            // 降级 user 侧带观察标记，原生层同样认文字。
            val isToolObs = m.role == "tool" ||
                clean.startsWith("【工具观察】")
            arr.put(JSONObject().put("role",
                    if (m.role == "tool") "user" else m.role)
                .put("content", headTail(
                    if (m.role == "tool")
                        "【工具观察】" + clean else clean,
                    if (isToolObs) 12000 else 800)))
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
            .put("max_tokens", 2048)
    }

    /**
     * 给选工具小模型的瘦身清单：全量 70 个工具的完整 schema 太大，
     * 路由请求慢、还容易选偏。保留名字/一句话说明/参数形状，
     * 去掉参数里的长说明文字；真执行仍走原工具，不受影响。
     */
    fun compactToolsJson(tools: List<Tool>): JSONArray =
        toolsJson(tools, compact = true)

    /**
     * 兼容模型把严格 JSON function-call 放进正文的情况。
     * 不把自然语言描述猜成命令；提取结果仍走工具队列的清单、
     * 参数、权限与风险确认闸门。
     */
    private fun parseTextualCalls(content: String): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        var i = 0
        while (i < content.length && out.size < 64) {
            val start = content.indexOf('{', i)
            if (start < 0) break
            var depth = 0
            var quoted = false
            var escaped = false
            var end = -1
            for (j in start until content.length) {
                val c = content[j]
                if (quoted) {
                    if (escaped) escaped = false
                    else if (c == '\\') escaped = true
                    else if (c == '"') quoted = false
                } else when (c) {
                    '"' -> quoted = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) { end = j + 1; break }
                    }
                }
            }
            if (end < 0) { i = start + 1; continue }
            i = end
            val obj = runCatching {
                JSONObject(content.substring(start, end))
            }.getOrNull() ?: continue
            val nested = obj.optJSONArray("tool_calls")
            val legacy = obj.optJSONObject("function_call")
            val entries = when {
                nested != null ->
                    (0 until nested.length()).mapNotNull { nested.optJSONObject(it) }
                legacy != null -> listOf(legacy)
                else -> listOf(obj)
            }
            for (entry in entries) {
                val fn = entry.optJSONObject("function") ?: entry
                val name = fn.optString("name").trim()
                val args = fn.opt("arguments")
                val argsJson = when (args) {
                    is JSONObject -> args.toString()
                    is String -> args
                    else -> ""
                }
                if (name.matches(Regex("[A-Za-z][A-Za-z0-9_-]{0,63}")) &&
                    argsJson.isNotBlank() &&
                    runCatching { JSONObject(argsJson) }.isSuccess)
                    out += name to argsJson
                if (out.size >= 64) break
            }
        }
        return out.distinct().take(64)
    }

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
        val calls = mutableListOf<Pair<String, String>>()
        if (arr == null || arr.length() == 0) {
            // 有些兼容接口忽略 tools，把 function-call JSON 放在 content。
            calls += parseTextualCalls(message.optString("content"))
        } else {
            for (i in 0 until arr.length()) {
                val (name, argsRaw) = arr.optJSONObject(i).toolCallParts()
                if (name.isEmpty() || name == NO_TOOL) continue
                // 同一工具同参数重复选只执行一次；不同参数保留
                val call = name to argsRaw.ifBlank { "{}" }
                if (call !in calls) calls += call
                if (calls.size >= 64) break
            }
        }
        calls.removeAll { it.first == NO_TOOL }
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
            .distinct().take(64)
        if (real.isNotEmpty()) return Pick.Tools(real)
        if (error.isNotBlank())
            return Pick.Failed(error + "，已直接聊天")
        return Pick.NoTool
    }
}
