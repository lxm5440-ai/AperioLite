package com.xlm.aperiolite.core

import com.xlm.aperiolite.data.ModelCapabilities
import com.xlm.aperiolite.data.ModelProfile
import com.xlm.aperiolite.data.ModelToolSupport
import com.xlm.aperiolite.data.Msg
import com.xlm.aperiolite.data.Store
import com.xlm.aperiolite.data.chatCompletionsUrl
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.toolCallParts
import com.xlm.aperiolite.tools.toolsJson
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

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
 * toolcall 必须带非空 tools 且只回一个工具选择，所以清单里额外放
 * 一个「不用工具」假工具让它能明确表示这句不用工具；它永远不进
 * 真工具清单、不执行。请求不带 stream（toolcall 不支持流式，
 * 实测带 stream 直接 400）。
 */
object AutoToolRouter {

    /** 清单里表示「这句不用工具」的假工具名，选它=直接聊天。 */
    const val NO_TOOL = "no_tool_needed"

    /** 一份已配配置（密钥用到时才解密，不在配对判断时反复走 Keystore）。 */
    data class Resolved(val profile: ModelProfile) {
        fun apiKey(store: Store): String = store.profileApiKey(profile.id)
        val label: String get() = profile.model.ifBlank { profile.name }
    }

    data class Route(val chat: Resolved, val router: Resolved) {
        fun statusText(): String =
            "自动工具路由：" + chat.label + " 聊天 + " +
                router.label + " 自动选工具（不用切换）"
    }

    sealed class Pick {
        object NoTool : Pick()
        data class Tool(val nameEn: String, val argsJson: String) : Pick()
        data class Failed(val reason: String) : Pick()
    }

    /**
     * 找自动配对；没有合适的返回 null（走原来的单模型路）。
     * 只看配置形状和有没有密钥，不解密、不发请求，界面每帧调用也便宜。
     */
    fun resolve(store: Store): Route? = resolveFrom(
        store.profiles(), store.currentProfile().id,
        currentVerdict = store.modelToolVerdict(),
        hasKey = { store.profileHasKey(it) })

    /** 配对纯逻辑（可单测）：见类头规则。currentVerdict 带上学到的
     *  「不支持」，未知模型被接口拒过工具后也能自动配对。 */
    fun resolveFrom(profiles: List<ModelProfile>, currentId: String,
                    currentVerdict: ModelToolSupport.Verdict,
                    hasKey: (String) -> Boolean): Route? {
        val usable = profiles.filter {
            it.model.isNotBlank() && it.baseUrl.startsWith("https://") &&
                hasKey(it.id)
        }
        if (usable.size < 2) return null
        val routers = usable.filter {
            ModelToolSupport.isToolOnlyModel(it.baseUrl, it.model)
        }
        if (routers.isEmpty()) return null
        // 当前是 toolcall 就用它选工具；否则用第一份 toolcall 配置
        val router = routers.firstOrNull { it.id == currentId }
            ?: routers.first()
        val chats = usable.filter { it.id != router.id && isChatCandidate(it) }
        if (chats.isEmpty()) return null
        // 当前是聊天模型就用它说话；当前是 toolcall 时优先纯聊天模型
        // （glm-4-flash 这类最需要路由补工具），其次任意能聊天的
        val chat = chats.firstOrNull { it.id == currentId }
            ?: chats.firstOrNull { toolVerdict(it) ==
                ModelToolSupport.Verdict.UNSUPPORTED }
            ?: chats.first()
        // 聊天模型自己支持工具就不用路由多此一举；未知先自己试，
        // 只有明确纯聊天、或当前选中的是 toolcall（借聊天模型说话）才配对。
        val currentIsRouter = currentId == router.id
        val chatVerdict = if (chat.id == currentId) currentVerdict
            else toolVerdict(chat)
        if (!currentIsRouter &&
            chatVerdict != ModelToolSupport.Verdict.UNSUPPORTED
        ) return null
        return Route(Resolved(chat), Resolved(router))
    }

    /** 能当聊天嘴巴的配置：不是选工具专用、不是生成/嵌入类、实测没判聊天✕。 */
    private fun isChatCandidate(p: ModelProfile): Boolean {
        if (ModelToolSupport.isToolOnlyModel(p.baseUrl, p.model)) return false
        if (p.caps.checked && p.caps.chat == ModelCapabilities.NO) return false
        val m = p.model.lowercase()
        if (listOf("embedding", "rerank", "whisper", "tts", "cogview",
                "cogvideo", "dall-e", "stable-diffusion", "seedream",
                "seedance").any { it in m }) return false
        return true
    }

    private fun toolVerdict(p: ModelProfile): ModelToolSupport.Verdict =
        when (p.caps.tools) {
            ModelCapabilities.YES -> ModelToolSupport.Verdict.SUPPORTED
            ModelCapabilities.NO -> ModelToolSupport.Verdict.UNSUPPORTED
            else -> ModelToolSupport.verdict(p.model, null)
        }

    /**
     * 问选工具模型这句要不要用工具（同步调用，放后台线程）。
     * 失败返回 Failed，调用方降级为直接聊天，不堵、不假装。
     */
    fun pick(store: Store, route: Route, tools: List<Tool>,
             history: List<Msg>, userText: String): Pick {
        val key = runCatching { route.router.apiKey(store).trim() }
            .getOrDefault("")
        if (key.isEmpty()) return Pick.Failed("选工具模型没填密钥")
        val body = runCatching { buildRequestBody(route.router.profile.model, tools,
            history, userText) }.getOrElse {
            return Pick.Failed("选工具请求组装失败，已直接聊天") }
        val client = SharedHttp.base.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .build()
        val req = runCatching { Request.Builder()
            .url(chatCompletionsUrl(route.router.profile.baseUrl))
            .header("Authorization", "Bearer " + key)
            .post(body.toString()
                .toRequestBody("application/json".toMediaType()))
            .build() }.getOrElse {
            return Pick.Failed("选工具地址不对，已直接聊天") }
        return try {
            client.newCall(req).execute().use { r ->
                if (!r.isSuccessful) {
                    val detail = runCatching {
                        SharedHttp.limitedTruncate(r, 4096)
                    }.getOrDefault("")
                    Pick.Failed("选工具模型返回失败（" + r.code + "）" +
                        if (detail.isBlank()) "" else "，已直接聊天")
                } else {
                    val raw = SharedHttp.limited(r, 512L * 1024)
                        ?: return Pick.Failed("选工具模型返回太大，已直接聊天")
                    parsePick(raw)
                }
            }
        } catch (_: Exception) {
            Pick.Failed("连不上选工具模型，已直接聊天")
        }
    }

    /** 路由请求体：真工具清单 +「不用工具」假工具，强制选一个，不带 stream。 */
    fun buildRequestBody(routerModel: String, tools: List<Tool>,
                         history: List<Msg>, userText: String): JSONObject {
        val arr = JSONArray()
        arr.put(JSONObject().put("role", "system").put("content",
            "你是工具路由器，只负责为用户这句话选一个最合适的工具，" +
                "不回答问题本身。需要查实时信息、操作手机、打开应用、" +
                "设提醒、记账、搜索、生成图片视频等办事请求，选对应工具，" +
                "参数按工具说明填，text/query/input 类参数填用户原话里" +
                "与办事相关的完整内容，不要改写关键数字和名字。" +
                "闲聊、打招呼、知识问答、写作翻译解释、观点讨论、" +
                "问原理，或现有工具办不了的事，选 " + NO_TOOL + "，" +
                "表示直接用聊天模型回答。拿不准要不要办事时选 " + NO_TOOL +
                "，不要乱选工具。"))
        // 带最近几句上下文，方便理解「刚才那个」「再来一次」这类指代；
        // 每句截断，路由请求保持小、快
        history.takeLast(6).forEach { m ->
            if (m.text.isBlank()) return@forEach
            arr.put(JSONObject().put("role", m.role)
                .put("content", m.text.take(500)))
        }
        arr.put(JSONObject().put("role", "user").put("content", userText))
        val toolArr = compactToolsJson(tools)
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
            .put("max_tokens", 512)
    }

    /**
     * 给选工具小模型的瘦身清单：全量 70 个工具的完整 schema 太大，
     * 路由请求慢、还容易选偏。保留名字/一句话说明/参数形状，
     * 去掉参数里的长说明文字；真执行仍走原工具，不受影响。
     */
    fun compactToolsJson(tools: List<Tool>): JSONArray {
        val full = toolsJson(tools)
        val out = JSONArray()
        for (i in 0 until full.length()) {
            val fn = full.getJSONObject(i).getJSONObject("function")
            val params = fn.optJSONObject("parameters") ?: JSONObject()
            out.put(JSONObject().put("type", "function").put("function",
                JSONObject().put("name", fn.getString("name"))
                    .put("description",
                        fn.optString("description").take(140))
                    .put("parameters", stripDescriptions(params))))
        }
        return out
    }

    private fun stripDescriptions(obj: JSONObject): JSONObject {
        val out = JSONObject()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (k == "description") continue
            out.put(k, when (val v = obj.opt(k)) {
                is JSONObject -> stripDescriptions(v)
                is JSONArray -> JSONArray().also { arr ->
                    for (i in 0 until v.length()) {
                        val item = v.opt(i)
                        arr.put(if (item is JSONObject)
                            stripDescriptions(item) else item)
                    }
                }
                else -> v
            })
        }
        return out
    }

    /**
     * 解析选工具模型的整段 JSON 回复。认不出/选了不用工具都按
     * NoTool 处理（直接聊天），绝不把解析失败冒充成已执行。
     * arguments 可能是 JSON 字符串，也可能是直接的对象，两种都认。
     */
    fun parsePick(raw: String): Pick {
        val message = runCatching {
            JSONObject(raw).getJSONArray("choices")
                .getJSONObject(0).getJSONObject("message")
        }.getOrNull() ?: return Pick.Failed("选工具模型返回看不懂，已直接聊天")
        val first = message.optJSONArray("tool_calls")?.optJSONObject(0)
        val (name, argsRaw) = first.toolCallParts()
        if (name.isEmpty() || name == NO_TOOL) return Pick.NoTool
        val args = argsRaw.ifBlank { "{}" }
        return Pick.Tool(name, args)
    }
}
