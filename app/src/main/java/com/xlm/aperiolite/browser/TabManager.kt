package com.xlm.aperiolite.browser

import org.json.JSONArray
import org.json.JSONObject

/**
 * 浏览器多标签 + 历史记录的纯逻辑层（无 Android / WebView 依赖，
 * 可在 JVM 单测里直接跑）。宿主是 ui/Browsers.kt 的
 * BaseBrowserActivity，本文件只管「有哪些标签、当前是哪个、
 * 切过去要不要重载、历史记什么」。
 *
 * 按 AP 真实宿主建模，不假装多 WebView 池：宿主只有一个
 * WebView（`web` 字段，自动化/下载/文件选择/渲染进程崩溃
 * 重建全绑在它上面），切标签就是拿它按目标网址重载。所以
 * 同一时刻只有当前标签 hasLiveView=true，其余一律
 * needsReload=true（页面状态不在了，切回去重新加载，登录
 * Cookie 在宿主那份存储里不受影响）。真做每标签一个 WebView
 * 的池要连宿主一起改、真机验过才算数，攒批阶段不贸然动
 * 能用的浏览器；到那天再改本层模型，不先写假的。
 *
 * 安全开关对齐宿主现状（不放宽）：那一个 WebView 由宿主按
 * 现有设置创建——javaScriptEnabled=true、
 * domStorageEnabled=true、databaseEnabled=true、
 * allowFileAccess=false（文件访问关）、
 * mixedContentMode=MIXED_CONTENT_COMPATIBILITY_MODE、
 * saveFormData=false、Cookie 接受含第三方并落盘、
 * onPermissionRequest 一律 deny（不给站点麦克风/摄像头）、
 * SSL 证书错误一律 cancel、非 http(s) 跳转经 safeExternalIntent
 * 净化（不许指定组件/指向本应用/file/content/javascript 拒）。
 * 本层不碰 WebSettings，切标签不新建 WebView，不存在
 * 「新标签更宽松」的口子。历史也只记 http(s) 页面，
 * javascript:/data:/file: 等不进历史。状态存宿主现有 prefs
 * 的 browser_state 一份字符串，不新增存储文件。
 */

/** 一个标签页的逻辑状态。hasLiveView 只对当前标签为 true
 *  （宿主那一个 WebView 正显示它）；其余标签 needsReload=true，
 *  切过去宿主按 url 在同一个 WebView 里重载。 */
data class BrowserTab(
    val id: Long,
    val title: String = "",
    val url: String = "",
    val createdAt: Long = 0L,
    val lastUsedAt: Long = 0L,
    val hasLiveView: Boolean = false,
    val needsReload: Boolean = false
) {
    /** 标签条上显示的名字：标题优先，空标题拿域名兜底，
     *  都没有（刚新建还没加载）显示「新标签页」。 */
    val displayTitle: String
        get() = title.trim().ifEmpty {
            hostOf(url).ifEmpty { "新标签页" }
        }

    companion object {
        /** 从网址里粗取域名（不引 Android Uri，纯字符串处理，
         *  坏网址返回空串不抛）。 */
        fun hostOf(url: String): String {
            val afterScheme = url.substringAfter("://", "")
            if (afterScheme.isEmpty()) return ""
            return afterScheme.substringBefore('/')
                .substringBefore('?').substringBefore('#')
                .substringAfterLast('@')
                .substringBefore(':')
                .trim()
        }
    }
}

/** 标签条标题截断：超长加省略号，避免一个长标题把标签条撑爆。
 *  maxChars 至少 2（1 个字 + 省略号）。 */
fun tabDisplayTitle(tab: BrowserTab, maxChars: Int = 12): String {
    val text = tab.displayTitle
    val limit = maxOf(2, maxChars)
    return if (text.length <= limit) text
        else text.take(limit - 1).trimEnd() + "…"
}

/** 关标签的结果：关掉的是哪个、关完当前落到哪个（null=没标签了，
 *  宿主决定是关浏览器还是开主页，本层不替宿主做主）。 */
data class CloseTabOutcome(
    val closed: BrowserTab,
    val newCurrentId: Long?
)

/** 切标签的结果：needsReload=true 时宿主须在那一个 WebView 里
 *  加载 tab.url（非当前标签的页面状态不在了）。切到已是当前
 *  且正显示的标签 needsReload=false，宿主不用重载。 */
data class SwitchTabOutcome(
    val tab: BrowserTab,
    val needsReload: Boolean,
    /** 本次切换后页面状态被丢掉的标签 id（原当前标签）；
     *  宿主只有一个 WebView、无需销毁什么，这是给上层记账的。 */
    val recycledIds: List<Long>
)

/**
 * 标签管理器。线程约定：只在主线程调用（与 WebView 同线程），
 * 本层不做同步。
 *
 * 标签可以开很多，但宿主只有一个 WebView：当前标签占着它
 * （hasLiveView=true），其余标签只留标题/网址、切回去重载。
 * 新建/切换/关当前后的落点都会把新当前提为活的、把原当前
 * 降为 needsReload，liveCount 恒 ≤1，与宿主实况一致。
 */
class TabManager(
    private val now: () -> Long = { System.currentTimeMillis() }
) {
    private val tabs = mutableListOf<BrowserTab>()
    private var nextId = 1L

    var currentId: Long? = null
        private set

    /** 标签列表快照（按打开顺序，标签条从左到右就是这个顺序）。 */
    fun tabs(): List<BrowserTab> = tabs.toList()

    fun currentTab(): BrowserTab? = tabs.firstOrNull { it.id == currentId }

    fun tab(id: Long): BrowserTab? = tabs.firstOrNull { it.id == id }

    fun liveCount(): Int = tabs.count { it.hasLiveView }

    /**
     * 新建标签。activate=true（默认）：立刻切过去占住那一个
     * WebView，原当前标签降为 needsReload（名单在
     * [NewTabOutcome.recycledIds]），宿主随后加载新标签网址。
     * activate=false：后台标签，只记标题/网址（needsReload=true，
     * 切过去时再加载），当前标签不动。
     */
    fun newTab(url: String = "", title: String = "",
               activate: Boolean = true): NewTabOutcome {
        val t = now()
        val tab = BrowserTab(
            id = nextId++, title = title, url = url,
            createdAt = t, lastUsedAt = t,
            hasLiveView = activate, needsReload = !activate)
        tabs.add(tab)
        if (!activate) return NewTabOutcome(tab, emptyList())
        currentId = tab.id
        return NewTabOutcome(tab, demoteOthers(tab.id))
    }

    data class NewTabOutcome(
        val tab: BrowserTab,
        val recycledIds: List<Long>
    )

    /**
     * 关闭标签。关当前标签的落点：优先右边相邻的（和主流浏览器
     * 一致），没有右边就左边相邻，都没有（只剩它一个）落点为
     * null。关非当前标签不影响当前。id 不存在返回 null。
     */
    fun closeTab(id: Long): CloseTabOutcome? {
        val index = tabs.indexOfFirst { it.id == id }
        if (index < 0) return null
        val closed = tabs.removeAt(index)
        if (currentId == id) {
            // 删掉后原右边邻居顶到 index 位；没有右边取新的末位
            currentId = when {
                tabs.isEmpty() -> null
                index < tabs.size -> tabs[index].id
                else -> tabs.last().id
            }
            // 落点标签变成当前、占住那一个 WebView：宿主关完
            // 立刻按它的网址重载（Browsers.kt onClose），故这里
            // 直接提为活的并刷新最近使用时间；其余标签保持
            // needsReload。关到没标签时无活标签。
            currentId?.let { promote(it) }
        }
        return CloseTabOutcome(closed, currentId)
    }

    /**
     * 切换到某标签：它占住那一个 WebView，原当前降为
     * needsReload。切到别的标签结果 needsReload 恒 true
     * （页面状态不在了，宿主按 tab.url 重载）；切到已是当前
     * 且正显示的标签是空操作，needsReload=false 不重载。
     * 刚恢复（fromJson）还没真加载的当前标签 needsReload=true，
     * 点它也要重载。id 不存在返回 null。
     */
    fun switchTo(id: Long): SwitchTabOutcome? {
        val index = tabs.indexOfFirst { it.id == id }
        if (index < 0) return null
        val before = tabs[index]
        val needsReload = before.needsReload || !before.hasLiveView
        currentId = id
        promote(id)
        return SwitchTabOutcome(tab(id)!!, needsReload, demoteOthers(id))
    }

    /** 页面标题变化（onReceivedTitle 时宿主调用）。空标题不覆盖
     *  已有标题（加载中途常先报空，别把好标题冲掉）。 */
    fun updateTitle(id: Long, title: String) {
        if (title.isBlank()) return
        replace(id) { it.copy(title = title.trim()) }
    }

    /** 页面网址变化（onPageStarted/Finished 时宿主调用）。
     *  换了网址标题先保留，等新标题来了再覆盖，避免标签条闪空。 */
    fun updateUrl(id: Long, url: String) {
        if (url.isBlank()) return
        replace(id) { it.copy(url = url) }
    }

    /** 标题+网址一次更新（宿主 onPageFinished 时调用）。
     *  更新的是当前标签 = 那一个 WebView 真把这页加载出来了，
     *  顺带把恢复后挂着的 needsReload 摘掉、记为活的。 */
    fun updatePage(id: Long, title: String, url: String) {
        updateUrl(id, url)
        updateTitle(id, title)
        if (id == currentId) promote(id)
    }

    /** 把某标签提为正显示的那个：活的、不欠重载、刷新使用时间。 */
    private fun promote(id: Long) = replace(id) {
        it.copy(lastUsedAt = now(), hasLiveView = true,
            needsReload = false)
    }

    /** 除 [keepId] 外所有还标着活的标签降为 needsReload
     *  （宿主只有一个 WebView，旧页面状态已不在），返回降级名单。 */
    private fun demoteOthers(keepId: Long): List<Long> {
        val demoted = mutableListOf<Long>()
        for (i in tabs.indices) {
            val t = tabs[i]
            if (t.id != keepId && t.hasLiveView) {
                tabs[i] = t.copy(hasLiveView = false, needsReload = true)
                demoted.add(t.id)
            }
        }
        return demoted
    }

    private inline fun replace(id: Long,
                               f: (BrowserTab) -> BrowserTab) {
        val index = tabs.indexOfFirst { it.id == id }
        if (index >= 0) tabs[index] = f(tabs[index])
    }

    /** 持久化：标签+当前+id 计数器。活/重载状态不落盘——
     *  进程重启后所有标签都按 needsReload 恢复（页面本来就
     *  没了），当前标签由宿主打开时加载。 */
    fun toJson(): String {
        val arr = JSONArray()
        for (tab in tabs) {
            arr.put(JSONObject()
                .put("id", tab.id)
                .put("title", tab.title)
                .put("url", tab.url)
                .put("createdAt", tab.createdAt)
                .put("lastUsedAt", tab.lastUsedAt))
        }
        return JSONObject()
            .put("tabs", arr)
            .put("currentId", currentId ?: JSONObject.NULL)
            .put("nextId", nextId)
            .toString()
    }

    companion object {
        /** 从 [toJson] 的字符串恢复。坏数据/空串返回空管理器，
         *  不抛异常让浏览器打不开。恢复的标签全部 needsReload、
         *  无活标签（宿主打开时加载当前标签，加载完 updatePage
         *  把它提为活的）；currentId 指向不存在的标签时落到末个。 */
        fun fromJson(json: String?,
                     now: () -> Long = { System.currentTimeMillis() }
        ): TabManager {
            val manager = TabManager(now)
            if (json.isNullOrBlank()) return manager
            runCatching {
                val root = JSONObject(json)
                val arr = root.optJSONArray("tabs") ?: JSONArray()
                var maxId = 0L
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optLong("id", 0L)
                    if (id <= 0L) continue
                    if (manager.tabs.any { it.id == id }) continue
                    manager.tabs.add(BrowserTab(
                        id = id,
                        title = o.optString("title"),
                        url = o.optString("url"),
                        createdAt = o.optLong("createdAt"),
                        lastUsedAt = o.optLong("lastUsedAt"),
                        hasLiveView = false, needsReload = true))
                    if (id > maxId) maxId = id
                }
                val savedCurrent = if (root.isNull("currentId")) null
                    else root.optLong("currentId").takeIf { it > 0L }
                manager.currentId =
                    savedCurrent?.takeIf { cid ->
                        manager.tabs.any { it.id == cid }
                    } ?: manager.tabs.lastOrNull()?.id
                manager.nextId = maxOf(
                    root.optLong("nextId", 0L), maxId + 1)
            }.onFailure {
                manager.tabs.clear()
                manager.currentId = null
                manager.nextId = 1L
            }
            return manager
        }
    }
}

/** 一条浏览历史。visitedAt 为毫秒时间戳。 */
data class HistoryEntry(
    val url: String,
    val title: String = "",
    val visitedAt: Long = 0L
) {
    val displayTitle: String
        get() = title.trim().ifEmpty {
            BrowserTab.hostOf(url).ifEmpty { url }
        }
}

/**
 * 浏览历史（纯逻辑）：最新在前，上限 [MAX_ENTRIES] 条，
 * 超限丢最旧的。连续访问同一网址只留一条（刷新其标题/时间），
 * 非连续的重复访问各记一条（那是真实的回访轨迹）。
 * 只记 http(s)，其余协议（javascript:/data:/file:/about: 等）
 * 不进历史，既防污染也防把敏感跳转留档。
 */
class BrowserHistory(
    val maxEntries: Int = MAX_ENTRIES,
    private val now: () -> Long = { System.currentTimeMillis() }
) {
    private val entries = mutableListOf<HistoryEntry>()

    /** 全部历史，最新在前（快照拷贝）。 */
    fun entries(): List<HistoryEntry> = entries.toList()

    val size: Int get() = entries.size

    /**
     * 记一条。返回是否真的记了（非 http(s)/空网址不记，返回
     * false）。与最新一条同址时合并：更新时间，标题非空才覆盖，
     * 不新增条目（页面内刷新/重定向回跳不刷屏）。
     */
    fun record(url: String, title: String = "",
               at: Long = now()): Boolean {
        val clean = url.trim()
        if (!isRecordable(clean)) return false
        val newest = entries.firstOrNull()
        if (newest != null && newest.url == clean) {
            entries[0] = newest.copy(
                title = title.trim().ifEmpty { newest.title },
                visitedAt = at)
            return true
        }
        entries.add(0, HistoryEntry(clean, title.trim(), at))
        trimToCap()
        return true
    }

    /** 按标题/网址搜索（不分大小写）；空关键词返回全部。 */
    fun search(query: String): List<HistoryEntry> {
        val q = query.trim()
        if (q.isEmpty()) return entries()
        return entries.filter {
            it.title.contains(q, ignoreCase = true) ||
                it.url.contains(q, ignoreCase = true)
        }
    }

    /** 删单条（网址+时间对号，同址多条只删指的那条）。 */
    fun remove(url: String, visitedAt: Long): Boolean =
        entries.removeAll { it.url == url && it.visitedAt == visitedAt }

    /** 清空全部历史。宿主「清除登录与缓存」时应一并调用。 */
    fun clear() = entries.clear()

    private fun trimToCap() {
        val cap = maxOf(1, maxEntries)
        while (entries.size > cap) entries.removeAt(entries.lastIndex)
    }

    fun toJson(): String {
        val arr = JSONArray()
        for (e in entries) {
            arr.put(JSONObject()
                .put("url", e.url)
                .put("title", e.title)
                .put("visitedAt", e.visitedAt))
        }
        return JSONObject().put("entries", arr).toString()
    }

    companion object {
        /** 历史上限条数。 */
        const val MAX_ENTRIES = 200

        fun isRecordable(url: String): Boolean =
            url.startsWith("http://") || url.startsWith("https://")

        /** 从 [toJson] 恢复：坏数据返回空历史不抛；非 http(s)
         *  条目丢弃；超上限只留最新的一批（按 visitedAt 降序
         *  重排后截断，防手改存档把顺序弄乱）。 */
        fun fromJson(json: String?,
                     maxEntries: Int = MAX_ENTRIES,
                     now: () -> Long = { System.currentTimeMillis() }
        ): BrowserHistory {
            val history = BrowserHistory(maxEntries, now)
            if (json.isNullOrBlank()) return history
            runCatching {
                val arr = JSONObject(json).optJSONArray("entries")
                    ?: JSONArray()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val url = o.optString("url").trim()
                    if (!isRecordable(url)) continue
                    history.entries.add(HistoryEntry(
                        url = url,
                        title = o.optString("title"),
                        visitedAt = o.optLong("visitedAt")))
                }
                history.entries.sortByDescending { it.visitedAt }
                history.trimToCap()
            }.onFailure { history.entries.clear() }
            return history
        }
    }
}

/**
 * 标签+历史一起持久化的编解码（宿主存一份字符串进现有
 * prefs 的 browser_state，不新增存储文件；两个浏览器进程
 * 各用各的 prefs，登录态与标签历史互不串）。
 * 任一部分坏了只丢那部分，另一部分照常恢复。
 */
object BrowserStateCodec {
    fun encode(tabs: TabManager, history: BrowserHistory): String =
        JSONObject()
            .put("tabs", JSONObject(tabs.toJson()))
            .put("history", JSONObject(history.toJson()))
            .toString()

    fun decode(json: String?,
               maxHistoryEntries: Int = BrowserHistory.MAX_ENTRIES,
               now: () -> Long = { System.currentTimeMillis() }
    ): Pair<TabManager, BrowserHistory> {
        if (json.isNullOrBlank())
            return TabManager(now) to
                BrowserHistory(maxHistoryEntries, now)
        val root = runCatching { JSONObject(json) }.getOrNull()
            ?: return TabManager(now) to
                BrowserHistory(maxHistoryEntries, now)
        return TabManager.fromJson(
            root.optJSONObject("tabs")?.toString(), now) to
            BrowserHistory.fromJson(
                root.optJSONObject("history")?.toString(),
                maxHistoryEntries, now)
    }
}
