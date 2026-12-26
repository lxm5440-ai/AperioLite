package com.xlm.aperiolite.data

import android.util.Base64
import com.xlm.aperiolite.core.AppLog
import com.xlm.aperiolite.core.AtomicFileStore
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

// 从 Store.kt 拆出（AP 技术点2 本地攒批）：不碰 SharedPreferences/
// 锁/缓存的纯编解码——模型名推断、对话页/历史/工作页 JSON 解析、
// 任务日志行、备份字符串封顶；2026-12-24 门禁收尾再并入工作页
// 序列化/读对话页文件/账号标识校验/外观键与外观备份（无状态纯逻辑，
// 外观备份的模式/模糊/压暗与取文件以参数传入）。坏数据留底仍走 Store.stashBadRaw，
// 以 onBadRaw 回调传入，行为不变；解析失败另记 AppLog.swallowed
// 留痕（以前只留底不记日志）。同包 internal，调用处不改名。

internal fun inferProfileName(base: String): String = when {
    HostGuard.isZhipu(base) -> "智谱"
    HostGuard.isArk(base) -> "豆包"
    HostGuard.isSiliconFlow(base) -> "硅基流动"
    HostGuard.hostMatches(base, "api.deepseek.com") -> "DeepSeek"
    HostGuard.isAnthropic(base) -> "Anthropic Claude"
    HostGuard.isScaleDown(base) -> "ScaleDown"
    HostGuard.isAmd(base) -> "AMD"
    else -> "我的模型"
}


internal fun chatPageToJson(pg: ChatPage): JSONObject =
    JSONObject().put("id", pg.id).put("title", pg.title.take(100))
        .put("updated", pg.updatedAt).put("renamed", pg.renamed)
        .put("msgs", msgsToJson(
            cleanMsgs(pg.msgs).takeLast(MAX_CHAT_PAGE_MSGS)))

internal fun chatPagesToJson(list: List<ChatPage>): JSONArray {
    val a = JSONArray()
    list.forEach { a.put(chatPageToJson(it)) }
    return a
}

internal fun parseChatPageObj(o: JSONObject): ChatPage? {
    val id = o.optLong("id")
    if (id == 0L) return null
    val arr = o.optJSONArray("msgs") ?: JSONArray()
    val ms = mutableListOf<Msg>()
    for (j in 0 until arr.length()) {
        val m = arr.optJSONObject(j) ?: continue
        msgFromJson(m)?.let { ms += it }
    }
    return ChatPage(
        id,
        (o.opt("title") as? String)?.trim()?.take(100) ?: "",
        o.optLong("updated"),
        cleanMsgs(ms).takeLast(MAX_CHAT_PAGE_MSGS),
        o.optBoolean("renamed", false)
    )
}

/** 旧版整串 chat_pages 解析（迁移/备份兼容用）。 */
internal fun parseChatPages(raw: String,
    onBadRaw: (String, String) -> Unit): List<ChatPage> = try {
    val a = JSONArray(raw)
    val out = mutableListOf<ChatPage>()
    for (i in 0 until a.length()) {
        val o = a.optJSONObject(i) ?: continue
        parseChatPageObj(o)?.let { out += it }
    }
    out.distinctBy { it.id }
        .sortedByDescending { it.updatedAt }.take(MAX_CHAT_PAGES)
} catch (apErr: Exception) { AppLog.swallowed("StoreCodecs", apErr);
    onBadRaw("chat_pages", raw)
    emptyList()
}

internal fun parseHistory(raw: String,
    onBadRaw: (String, String) -> Unit): List<Msg> = try {
    val a = JSONArray(raw)
    val out = mutableListOf<Msg>()
    // 一条坏了只跳过一条，不让整段历史陪葬（下次保存还会把空列表写回去永久丢）
    for (i in 0 until a.length()) {
        val o = a.optJSONObject(i) ?: continue
        msgFromJson(o)?.let { out += it }
    }
    cleanMsgs(out)
} catch (apErr: Exception) { AppLog.swallowed("StoreCodecs", apErr);
    onBadRaw("history", raw)
    emptyList()
}

internal fun parseWorkPages(raw: String,
    onBadRaw: (String, String) -> Unit): List<WorkPage> = try {
    val a = JSONArray(raw)
    val out = mutableListOf<WorkPage>()
    for (i in 0 until a.length()) {
        val o = a.optJSONObject(i) ?: continue
        val ctxArr = o.optJSONArray("context") ?: JSONArray()
        val ctx = mutableListOf<Msg>()
        for (j in 0 until ctxArr.length()) {
            val m = ctxArr.optJSONObject(j) ?: continue
            msgFromJson(m)?.let { ctx += it }
        }
        val (createdText, createdMs) =
            workCreatedPair(o.opt("created"), o.optLong("createdMs"))
        out += WorkPage(
            o.optLong("id"),
            (o.opt("title") as? String)?.trim()?.take(100)?.ifEmpty { "工作页" }
                ?: "工作页",
            createdText,
            cleanMsgs(ctx).takeLast(MAX_WORK_CONTEXT),
            createdMs
        )
    }
    out.distinctBy { it.id }.take(MAX_WORK_PAGES)
} catch (apErr: Exception) { AppLog.swallowed("StoreCodecs", apErr);
    onBadRaw("work_pages", raw)
    emptyList()
}

internal fun taskLogLines(entries: List<String>): String =
    entries.joinToString("") {
        JSONObject().put("t", it).toString() + "\n"
    }

/** 把 JSON 对象里的字符串值封顶+脱敏，防一条超长记录撑爆
 *  存储和备份，学习记录里的密钥形状也不落盘原文。 */
internal fun capJsonStrings(o: JSONObject, maxChars: Int): JSONObject {
    val out = JSONObject()
    val keys = o.keys()
    while (keys.hasNext()) {
        val k = keys.next()
        val v = o.opt(k)
        out.put(k, if (v is String)
            LogRedact.redact(v).take(maxChars) else v)
    }
    return out
}

internal fun appearanceKey(target: String): String? = when (target) {
    "all", "chat", "sidebar", "settings", "avatar", "userAvatar", "orb" -> "appearance_$target"
    else -> null
}

internal fun appearanceBackupJson(mode: String, blur: Float, dim: Float,
    fileFor: (String) -> File?): JSONObject {
    val images = JSONObject()
    if (true) { // 外观图恒含备份
        listOf("all", "chat", "sidebar", "settings", "avatar", "userAvatar", "orb").forEach { target ->
            fileFor(target)?.let { f ->
                if (f.length() in 1..3_000_000) {
                    runCatching {
                        images.put(target, Base64.encodeToString(
                            f.readBytes(), Base64.NO_WRAP))
                    }.onFailure { AppLog.swallowed("Store", it) }
                }
            }
        }
    }
    return JSONObject()
        .put("mode", mode)
        .put("blur", blur.toDouble())
        .put("dim", dim.toDouble())
        .put("includeImages", true)
        .put("images", images)
}

/** 工作页序列化（后台落盘/备份导出共用一份口径）。 */
internal fun workPagesJson(list: List<WorkPage>): JSONArray {
    val a = JSONArray()
    // 工作页最新在前，封顶取前 20；同 id 只留一份
    list.distinctBy { it.id }.take(MAX_WORK_PAGES).forEach { p ->
        a.put(
            JSONObject().put("id", p.id)
                .put("title", p.title.trim().take(100).ifEmpty { "工作页" })
                .put("created", p.createdAtText().take(50))
                .put("createdMs", if (p.createdAtMs > 0L)
                    p.createdAtMs
                    else parseWorkCreatedAtMs(p.createdAt))
                .put(
                    "context",
                    msgsToJson(cleanMsgs(p.context)
                        .takeLast(MAX_WORK_CONTEXT))
                )
        )
    }
    return a
}

/** 读一页文件；坏了改名 .bad 留底待找回，不让坏页拖垮全部。 */
internal fun readChatPageFile(f: File, expectId: Long): ChatPage? {
    if (!f.isFile) return null
    val page = try {
        if (f.length() > 16_000_000L) null
        else parseChatPageObj(JSONObject(f.readText(Charsets.UTF_8)))
            ?.takeIf { expectId == 0L || it.id == expectId }
    } catch (apErr: Exception) { AppLog.swallowed("Store", apErr); null }
    if (page == null) {
        runCatching {
            val bad = File(f.parentFile, f.name + ".bad")
            if (bad.exists()) bad.delete()
            AtomicFileStore.renameNoOverwrite(f, bad)
        }.onFailure { AppLog.swallowed("Store", it) }
    }
    return page
}

/** 账号标识格式对不对；空标识算没填，不算格式错。界面和恢复共用同一套判断。 */
internal fun accountIdValid(type: String, id: String): Boolean {
    if (id.isEmpty()) return true
    if (id.any { it.isWhitespace() }) return false
    return when (type) {
        "github" -> id.matches(cachedRegexData4)
        else -> false
    }
}

internal fun sameAccountId(type: String, a: String, b: String): Boolean =
    a.equals(b, ignoreCase = true)

// 读对话页文件（2026-12-24 修复批从 Store.kt 拆出，
// 巨型文件棘轮 3760）：扩展函数，目录/页文件路径走
// internal，表达式与文案原文未动。
/**
 * 从 per-page 文件读全部页，返回（页列表，名册里的当前页 id）；
 * 完全没有文件返回 null（走旧整串迁移）。名册坏了改名留底，
 * 改扫目录里的页文件恢复；名册在但页文件缺失/损坏只丢那页。
 * 调用方持 chatFileLock。
 */
internal fun Store.readChatPagesFromFiles(): Pair<List<ChatPage>, Long>? {
    val dir = chatPagesDir()
    if (!dir.isDirectory) return null
    val index = chatIndexFile()
    if (index.isFile) {
        val parsed = try {
            val o = JSONObject(index.readText(Charsets.UTF_8))
            val idsArr = o.optJSONArray("ids") ?: JSONArray()
            val ids = mutableListOf<Long>()
            for (i in 0 until idsArr.length()) {
                val id = idsArr.optLong(i)
                if (id != 0L && id !in ids) ids += id
            }
            ids to o.optLong("current", 0L)
        } catch (apErr: Exception) { AppLog.swallowed("Store", apErr); null }
        if (parsed != null) {
            val pages = parsed.first.mapNotNull { id ->
                readChatPageFile(chatPageFile(id), id)
            }.sortedByDescending { it.updatedAt }
                .take(MAX_CHAT_PAGES)
            return pages to parsed.second
        }
        runCatching {
            val bad = File(dir, "index.json.bad")
            if (bad.exists()) bad.delete()
            AtomicFileStore.renameNoOverwrite(index, bad)
        }.onFailure { AppLog.swallowed("Store", it) }
    }
    // 没名册（或名册坏了）：扫页文件恢复，不整份陪葬
    val files = dir.listFiles { f ->
        f.name.matches(cachedRegexData3)
    } ?: return null
    if (files.isEmpty()) return null
    val pages = files.mapNotNull { f ->
        val id = f.name.removePrefix("page_")
            .removeSuffix(".json").toLongOrNull() ?: 0L
        readChatPageFile(f, id)
    }.distinctBy { it.id }
        .sortedByDescending { it.updatedAt }.take(MAX_CHAT_PAGES)
    return if (pages.isEmpty()) null else pages to 0L
}
