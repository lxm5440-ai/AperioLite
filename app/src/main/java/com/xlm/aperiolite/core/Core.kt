package com.xlm.aperiolite.core

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.speech.SpeechRecognizer
import com.xlm.aperiolite.data.LogRedact
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.Tool
import com.xlm.aperiolite.tools.ToolResult
import com.xlm.aperiolite.tools.defaultTools
import com.xlm.aperiolite.tools.safe
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * Aperio 只有聊天、工作两区，不做多余分组（工作区分组不吸收）。
 * 核心四条硬规矩：能直达就直达、直接执行（支付购买类先确认）、失败明说、一键停止。
 */
data class CapabilityItem(val name: String, val ready: Boolean, val note: String)

/**
 * 任务开始时扫一遍系统本身有的能力，充分利用、不瞎猜：
 * 直达工具、办事通道、账号、语音输入、悬浮窗、插件。
 * 结果缓存 5 分钟，开关/权限变化后由界面层 invalidate，不拖慢任务。
 */
object CapabilityScanner {
    private const val CACHE_MS = 5 * 60 * 1000L
    @Volatile private var cachedAt = 0L
    private var cached: List<CapabilityItem> = emptyList()
    private var cachedKey = ""

    fun invalidate() { cachedAt = 0L; cachedKey = "" }

    @Synchronized
    fun scan(
        ctx: Context,
        tools: List<Tool>,
        accountNotes: List<CapabilityItem> = emptyList(),
        force: Boolean = false
    ): List<CapabilityItem> {
        // 缓存必须认入参：工具清单/账号说明变了就重扫，不能拿旧结果糊弄新状态
        val key = tools.joinToString(",") { it.safe().nameEn } + "|" +
            accountNotes.joinToString(",") { it.name + "=" + it.ready }
        val now = System.currentTimeMillis()
        if (!force && cached.isNotEmpty() && key == cachedKey &&
            now - cachedAt < CACHE_MS) return cached
        val items = mutableListOf<CapabilityItem>()
        tools.forEach { raw ->
            val t = raw.safe()
            val ok = t.available()
            items += CapabilityItem("工具·${t.name}", ok,
                if (ok) t.description else "当前不可用")
        }
        // 单个探测抛异常只少报这一项，不拖垮整次扫描
        try {
            ChannelPolicy.probe(ctx).forEach {
                items += CapabilityItem("通道·${it.channel.label}", it.ready, it.note)
            }
        } catch (_: Exception) {
            items += CapabilityItem("通道", false, "通道状态探测失败")
        }
        items += accountNotes
        val voiceOk = try { SpeechRecognizer.isRecognitionAvailable(ctx) } catch (_: Exception) { false }
        items += CapabilityItem("语音输入", voiceOk,
            if (voiceOk) "系统语音识别可用，点麦克风说话" else "本机没有可用的语音识别服务")
        val overlayOk = OverlayReserve.canDraw(ctx)
        items += CapabilityItem("悬浮窗", overlayOk,
            if (overlayOk) "已授权，可在权限页开启光点" else "未授权，需要时在设置里开启")
        val pluginTools = PluginRegistry.activeTools()
        items += CapabilityItem("插件", pluginTools.isNotEmpty(),
            if (pluginTools.isEmpty()) "暂无已启用插件"
            else "已启用工具：" + pluginTools.joinToString("、") { it.safe().name })
        cached = items; cachedAt = now; cachedKey = key
        return items
    }

    /**
     * 给模型的能力说明。纯聊天模型绝不能收到整份「工具·…」清单：
     * 它没有真调用通道，只会把清单和调用过程写成正文冒充执行。
     * 这类模型只告诉它办不了、该让用户说什么直达触发词。
     */
    fun summaryForModel(
        items: List<CapabilityItem>, canCallTools: Boolean = true
    ): String {
        if (!canCallTools) return "当前模型不能调用工具：不要列工具清单，" +
            "不要写「工具·…」，不要声称正在搜索、打开应用或执行。" +
            "用户要办事或查实时信息时，明说当前模型办不了，请他说直达触发词" +
            "（如「搜索…」「打开…」「查看附近的酒店」）或切换支持工具的模型。"
        fun clean(n: String) = n.replace(Regex("[\\r\\n]+"), " ").take(40)
        val ready = items.filter { it.ready }.map { clean(it.name) }
        val notReady = items.filter { !it.ready }.map { clean(it.name) }
        return "本机当前可用能力：" + ready.joinToString("、").ifEmpty { "无" } +
            "。暂不可用：" + notReady.joinToString("、").ifEmpty { "无" } +
            "。需要工具时只能通过接口 tool_calls 真调用，禁止在正文写工具名冒充调用；" +
            "不可用的不要假装能办，说明卡在哪、怎么开启。"
    }
}

/** 悬浮窗权限探测与引导（云朵窗本体在 ui/FloatingDot.kt）。 */
object OverlayReserve {
    fun canDraw(ctx: Context): Boolean = try {
        Settings.canDrawOverlays(ctx)
    } catch (_: Exception) { false }

    fun guideIntent(ctx: Context): Intent =
        Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:" + ctx.packageName)
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun statusText(ctx: Context): String =
        if (canDraw(ctx)) "悬浮窗：已授权，可开启流光光点（贴边半隐藏，点开小窗，长按说话，拖到底部隐藏）"
        else "悬浮窗：未授权，点「去开启」在系统设置里允许 Aperio 显示在其他应用上层"
}

/**
 * 第一层：直达路由，关键词命中直接走工具，不靠模型，纯聊天模型也能办事。
 * 单个工具 available/match 抛异常只跳过它；返回统一包 SafeTool，
 * 后面确认卡 describe、执行 run 都不会被坏插件拖闪退。
 * 禁止级（BLOCK）只在没有别的可用工具命中时才返回，让界面明说拒绝，
 * 不让一个禁止级插件挡住本来能办的核心工具。
 */
object DirectRouter {
    fun route(text: String, tools: List<Tool>): Tool? {
        val t = text.trim()
        if (t.isEmpty() || t.length > 2000) return null
        if (listOf("不要", "别", "不用", "不喜欢", "不想").any { t.startsWith(it) }) {
            return null
        }
        val hits = tools.map { it.safe() }.filter { it.available() && it.match(t) }
        val sorted = hits.sortedBy { if (it.risk == Risk.SAFE) 0 else 1 }
        return sorted.firstOrNull { it.risk != Risk.BLOCK } ?: sorted.firstOrNull()
    }

    /**
     * 一句话几件直达事（如「查电量，打开微信；再搜索新闻」）：
     * 按标点/然后/接着/顺便切段，每段都真命中直达工具才算多件，
     * 返回 (工具， 该段原话) 逐个执行；有一段没命中就返回空，
     * 调用方退回单工具 route(整句)，不把搜索词/长句误拆。
     * 上限由执行队列封顶并明说，这里不先吞掉。
     */
    fun routeAll(text: String, tools: List<Tool>): List<Pair<Tool, String>> {
        val t = text.trim()
        if (t.isEmpty() || t.length > 2000) return emptyList()
        val parts = t.split(
            Regex("[；;。\\n，,、]|然后|接着|顺便|还有"))
            .map { it.trim().trim('，', ',', '、', '；', ';', ' ', '。')
                .removePrefix("再").trim() }
            .filter { it.length >= 2 }
        if (parts.size < 2) return emptyList()
        val hits = parts.map { p -> route(p, tools)?.let { it to p } }
        if (hits.any { it == null }) return emptyList()
        val distinct = hits.filterNotNull()
            .distinctBy { it.first.nameEn to it.second }
        return if (distinct.size >= 2) distinct else emptyList()
    }
}

// 第二层（模型挑工具）实现在 ui 层 streamChat：tools 参数 + tool_calls 解析，
// 自动判断模型是否支持、无手动开关，与第一层共用 Tool 接口和确认闸门。

/** 任务日志：工作区展示，封顶防无限涨；learnHint 供以后同类任务改进。 */
object TaskLog {
    private const val MAX = 100
    private val entries = mutableListOf<String>()
    /** 持久化回调由界面层注入（存本地），重启不丢；核心不直接碰存储。 */
    var onChange: ((List<String>) -> Unit)? = null
    @Synchronized
    fun restore(saved: List<String>) {
        // 旧持久化日志可能带密钥原文，恢复进内存时先脱敏
        entries.clear()
        entries += saved.takeLast(MAX).map { LogRedact.redact(it) }
    }
    fun clear() {
        synchronized(this) { entries.clear() }
        try { onChange?.invoke(emptyList()) } catch (_: Exception) { }
    }
    fun log(s: String) {
        val snap: List<String>
        synchronized(this) {
            // 用户原话可能带换行和密钥：脱敏后一行一条，压空格封顶
            entries += java.text.SimpleDateFormat("M月d日 HH:mm", java.util.Locale.CHINA).format(java.util.Date()) + " " + LogRedact.redact(s).replace(Regex("[\\r\\n]+"), " ").take(200)
            while (entries.size > MAX) entries.removeAt(0)
            snap = entries.toList()
        }
        // 存盘回调放锁外：回调里写文件慢，不能堵住别的线程记日志
        try { onChange?.invoke(snap) } catch (_: Exception) { }
        AppLog.log("任务", s)
    }
    /** 界面读快照，不直接碰内部列表，避免边写边读。 */
    @Synchronized fun snapshot(): List<String> = entries.toList()
    fun learnHint(): String = TaskLearning.hintFor("")
}

data class TaskRecord(
    val toolName: String,
    val intent: String,
    val ok: Boolean,
    val detail: String,
    val at: Long
)

/**
 * 任务学习：同类任务第二次要比第一次好。
 * 记录每次工具成败与原因，持久化由界面层注入；下次同类任务把经验
 * 喂回模型和确认卡（上次怎么成的/卡在哪），失败不盲重试。
 */
object TaskLearning {
    private const val MAX = 200
    private val records = mutableListOf<TaskRecord>()
    var onChange: ((List<TaskRecord>) -> Unit)? = null

    @Synchronized
    fun restore(saved: List<TaskRecord>) {
        // 旧学习记录恢复时脱敏，经验提示喂回模型不带密钥原文
        records.clear()
        records += saved.takeLast(MAX).map {
            it.copy(intent = LogRedact.redact(it.intent),
                detail = LogRedact.redact(it.detail))
        }
    }

    fun record(toolName: String, intent: String, ok: Boolean, detail: String) {
        val snap: List<TaskRecord>
        synchronized(this) {
            records += TaskRecord(
                toolName.replace(Regex("[\\r\\n]+"), " ").take(40),
                LogRedact.redact(intent)
                    .replace(Regex("[\\r\\n]+"), " ").take(120),
                ok,
                LogRedact.redact(detail)
                    .replace(Regex("[\\r\\n]+"), " ").take(200),
                System.currentTimeMillis()
            )
            while (records.size > MAX) records.removeAt(0)
            snap = records.toList()
        }
        try { onChange?.invoke(snap) } catch (_: Exception) { }
    }

    /**
     * 与当前说法最像的历史经验：同工具或关键词重叠，成功失败都报。
     * intent 为空时返回最近 3 条（工作页「最近经验」用）。
     * 只重叠一个常见二字词（如「打开」）不算同类，免得拿无关经验误导模型；
     * 说法很短时放宽到重叠 1 个。
     */
    @Synchronized
    fun hintFor(intent: String): String {
        if (records.isEmpty()) return ""
        val keys = keywords(intent)
        val need = if (keys.size <= 2) 1 else 2
        val similar = records.filter { r ->
            keys.isEmpty() || keywords(r.intent).intersect(keys).size >= need ||
                (intent.isNotEmpty() && r.toolName.isNotEmpty() && r.toolName in intent)
        }.takeLast(3)
        if (similar.isEmpty()) return ""
        return similar.joinToString("；") { r ->
            "上次「${r.intent}」用${r.toolName}" +
                if (r.ok) "成功" else "失败（${r.detail.take(60)}），这次避开同样问题"
        }
    }

    /** 工作区展示：每个工具成功率，一眼看出哪个工具不靠谱。 */
    @Synchronized
    fun statsText(): String {
        if (records.isEmpty()) return "还没有学习记录，办过事后这里会记成败经验。"
        return records.groupBy { it.toolName }.entries.joinToString("\n") { (name, list) ->
            val okCount = list.count { it.ok }
            "$name：$okCount/${list.size} 成功"
        }
    }

    private fun keywords(s: String): Set<String> =
        s.replace(Regex("[^\\u4e00-\\u9fa5a-zA-Z0-9]"), " ")
            .split(" ").filter { it.length >= 2 }.toSet() +
            // 中文没空格：再取二字滑窗，提高同类匹配
            s.filter { it in '\u4e00'..'\u9fa5' }
                .windowed(2).toSet()
}

/**
 * 停止开关（最高权限）。
 * 光靠布尔值不够：用户停止后马上发新任务，reset() 会把标记清掉，
 * 旧任务的工具/网络线程再查 stopped 就误以为没停、继续执行。
 * 所以每次 stop/reset 都推进代次（generation），旧任务拿着旧令牌
 * （token）一查就知道自己已被作废，哪怕新任务已经开始。
 * 工具线程在 runToolSafely 里 bindCurrent() 绑定令牌，工具内部用
 * shouldAbort() 自查；联网等可取消的活儿用 addListener 注册取消动作，
 * 点停止立刻真取消，不等超时。
 */
object Stop {
    @Volatile var stopped = false
        private set
    private val gen = AtomicLong(0)
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val bound = object : InheritableThreadLocal<Long?>() {}

    val generation: Long get() = gen.get()

    fun stop() {
        stopped = true
        gen.incrementAndGet()
        listeners.forEach { try { it() } catch (_: Exception) { } }
    }

    fun reset() {
        stopped = false
        gen.incrementAndGet()
    }

    /** 任务开始时领令牌，之后 isStopped(token) 判断自己是否被停/被新任务取代。 */
    fun token(): Long = gen.get()

    fun isStopped(token: Long): Boolean = stopped || token != gen.get()

    /** 把当前代次绑到本线程（子线程继承），工具内部 shouldAbort() 用。 */
    fun bindCurrent(): Long {
        val t = gen.get(); bound.set(t); return t
    }

    /**
     * 把任务开始时领的令牌绑到本线程（子线程继承）。
     * 执行工具必须绑任务自己的令牌，不能绑执行那一刻的当前代次：
     * 旧任务排队/等确认期间用户停了又发新任务（reset 推进代次），
     * 绑当前代次会让旧工具顶着新令牌「复活」真执行；
     * 绑旧令牌则 shouldAbort() 一查就知道自己已被作废。
     */
    fun bindToken(token: Long) { bound.set(token) }

    fun unbindCurrent() { bound.remove() }

    /** 本线程的任务是否该停：已点停止，或令牌已被新任务取代。没绑令牌时只看布尔。 */
    fun shouldAbort(): Boolean {
        if (stopped) return true
        val t = bound.get() ?: return false
        return t != gen.get()
    }

    /** 注册停止时立刻执行的取消动作（如取消网络请求）；返回注销函数。 */
    fun addListener(l: () -> Unit): () -> Unit {
        listeners += l
        return { listeners -= l }
    }
}

/**
 * 长工具进度（生成视频要等几分钟这类）：工具在后台线程 report，
 * 界面层执行前挂 listener 把进度刷到活动条/通话胶囊，用户不用对着
 * 「正在做…」干等猜是不是卡死了。带停止代次：旧任务被停后迟到的
 * 进度不许串进新任务；没挂 listener 时 report 是空操作。
 */
object ToolProgress {
    @Volatile private var listener: ((String) -> Unit)? = null
    @Volatile private var token: Long = -1L

    /** 界面层执行工具前挂上；返回注销函数，执行完必须注销。 */
    fun listen(onProgress: (String) -> Unit): () -> Unit {
        token = Stop.generation
        listener = onProgress
        return {
            if (listener === onProgress) {
                listener = null; token = -1L
            }
        }
    }

    fun report(text: String) {
        if (Stop.shouldAbort()) return
        val l = listener ?: return
        if (token != Stop.generation) return
        try { l(text) } catch (_: Exception) { }
    }
}

/** 后面加东西的预留接口：都以 Tool 形式接入，不改核心、不加分组。扩展能力走 Plugin 接口接，不进核心。 */
interface Plugin { val name: String; fun tools(): List<Tool> }

/** 插件清单：所有脚本/包统一声明，不进核心。 */
data class PluginManifest(
    val id: String, val name: String, val version: String,
    val apiVersion: Int, val minHostVersionCode: Int,
    val permissions: List<String> = emptyList(),
    /** 必要插件：核心日常能力，只可开关、不可删除，免得删了助手残废。 */
    val essential: Boolean = false,
    val description: String = "",
    /** 来源：内置 / 粘贴代码 / 导入文件 / 导入包 / 旧插件转代码，界面明示。 */
    val source: String = "内置"
)

/**
 * 插件注册表：接口只增不改，宿主兼容最近两个大版本；
 * 工具重名整包拒绝并明说冲突，单个插件坏不拖垮全应用，开关用户自己管。
 */
object PluginRegistry {
    const val HOST_API = 1
    // 注册时把工具清单快照下来：之后不再反复调插件 tools()。
    // 否则插件每次返回不同清单能绕过重名检查，界面每次重组也白调一遍。
    private data class Entry(
        val manifest: PluginManifest, val plugin: Plugin, val tools: List<Tool>
    )
    private val plugins = mutableListOf<Entry>()
    private val enabled = mutableSetOf<String>()
    private val nameEnPattern = Regex("[a-zA-Z0-9_-]{1,64}")

    @Synchronized
    fun register(
        manifest: PluginManifest, plugin: Plugin, hostVersionCode: Int,
        reservedNameEn: Set<String> = emptySet()
    ): ToolResult {
        if (manifest.id.isBlank() || manifest.name.isBlank())
            return ToolResult(false, "插件清单不完整（缺编号或名字），未加载")
        if (manifest.apiVersion !in (HOST_API - 1)..HOST_API)
            return ToolResult(false, "插件「${manifest.name}」接口版本不兼容，未加载")
        if (hostVersionCode < manifest.minHostVersionCode)
            return ToolResult(false, "插件「${manifest.name}」需要更新的 Aperio，未加载")
        if (plugins.any { it.manifest.id == manifest.id })
            return ToolResult(false, "插件「${manifest.name}」已注册，未重复加载")
        // 单个插件坏不拖垮全应用：tools() 抛异常只拒这个插件
        val newTools = try { plugin.tools().map { it.safe() } } catch (_: Exception) {
            return ToolResult(false, "插件「${manifest.name}」工具清单读不了，未加载")
        }
        if (newTools.any { it.name.isBlank() || !nameEnPattern.matches(it.nameEn) })
            return ToolResult(false, "插件「${manifest.name}」有工具名字不合规，整包未加载")
        if (newTools.map { it.nameEn }.distinct().size != newTools.size)
            return ToolResult(false, "插件「${manifest.name}」自己有重名工具，整包未加载")
        // 核心工具名永远保留，调用方忘了传 reserved 也不能被插件顶掉
        val names = reservedNameEn + defaultTools().map { it.nameEn } +
            plugins.flatMap { it.tools }.map { it.nameEn }
        val clash = newTools.firstOrNull { it.nameEn in names }
        if (clash != null)
            return ToolResult(false, "插件「${manifest.name}」工具 ${clash.nameEn} 与已有冲突，整包未加载")
        // 中文名也查重:确认卡/学习记录按中文名,同名会混淆抢路由
        val cnNames = defaultTools().map { it.name } +
            plugins.flatMap { it.tools }.map { it.name }
        val cnClash = newTools.firstOrNull { it.name in cnNames }
        if (cnClash != null)
            return ToolResult(false,
                "插件「${manifest.name}」工具名「${cnClash.name}」与已有工具重名，整包未加载，改个名字再导入")
        plugins += Entry(manifest, plugin, newTools)
        return ToolResult(true, "插件「${manifest.name}」已注册，启用后可用")
    }

    @Synchronized fun setEnabled(id: String, on: Boolean) {
        if (on) enabled += id else enabled -= id
    }

    @Synchronized fun isEnabled(id: String): Boolean = id in enabled

    @Synchronized fun activeTools(): List<Tool> =
        plugins.filter { it.manifest.id in enabled }.flatMap { it.tools }

    @Synchronized fun manifests(): List<PluginManifest> = plugins.map { it.manifest }

    /** 备份恢复后整表重建用：先清空再按存储重新注册，开关状态由存储决定。 */
    @Synchronized fun clearAll() { plugins.clear(); enabled.clear() }

    /** 删除插件：必要插件拒绝删除并明说；删掉的由界面层持久化，重启不复活。 */
    @Synchronized fun unregister(id: String): ToolResult {
        val entry = plugins.firstOrNull { it.manifest.id == id }
            ?: return ToolResult(false, "没有这个插件，未删除")
        if (entry.manifest.essential)
            return ToolResult(false, "「" + entry.manifest.name + "」是必要插件，不能删除，只能关闭")
        plugins.remove(entry); enabled -= id
        return ToolResult(true, "已删除插件「" + entry.manifest.name + "」")
    }
}
// 通道不写死只 Shizuku：直达优先，根/Shizuku/无障碍按已授权择优，见 ChannelPolicy。
// 电脑互联、唤醒词、读界面等没有真实实现前不留空接口，免得假装已接通。
