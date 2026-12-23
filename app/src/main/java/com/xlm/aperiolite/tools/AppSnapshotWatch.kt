package com.xlm.aperiolite.tools

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import com.xlm.aperiolite.backup.JsonEnvelope
import com.xlm.aperiolite.core.AtomicFileStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexAppSnapshotWatch1 by lazy { Regex(
            "[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+") }
private val cachedRegexAppSnapshotWatch2 by lazy { Regex("[\\w\\-\\u4e00-\\u9fa5]+\\.json") }
private val cachedRegexAppSnapshotWatch3 by lazy { Regex(
                    "[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z]" +
                        "[A-Za-z0-9_]*)+") }

/**
 * 应用分析快照对比 + 关注应用订阅清单（合并成一个工具，
 * 借鉴应用清单审计的设计，只借设计不抄代码）：
 *
 * - 快照：把系统让本应用看到的已装应用存成 JSON
 *   （包名/名称/版本/权限[申请+已授予]/安装来源/大小/
 *   系统应用标记），存应用私有目录，只留最近 10 份；
 * - 对比：拿一份旧快照和现在比，报新增/消失（卸载或
 *   不再可见）/升级/降级/权限变化，并标注可见范围——
 *   Android 11+ 包可见性下没声明 QUERY_ALL_PACKAGES 时
 *   只能看到一部分，本应用清单已声明该权限，但结果仍
 *   以系统实际返回为准，不把「没看到」说成「没装」；
 * - 关注清单：用户订阅关注的应用包名清单，可增删查，
 *   对比时关注应用的变化单独标出；JSON 导入导出复用
 *   备份信封（JsonEnvelope：app/kind/version/sha256），
 *   导入按包名查重合并（已有保留、新增加入、重复计数），
 *   也接受无信封的裸 JSON 并明说未做完整性校验。
 *
 * 不新增插件：挂在现有「应用管理」插件包里，默认开关
 * 不动；不弹确认（确认只留支付类）。
 */
object AppSnapshotWatch {
    const val WATCH_KIND = "app-watchlist"
    private const val MAX_SNAPSHOTS = 10
    private const val MAX_WATCH = 500

    data class AppEntry(
        val pkg: String,
        val label: String,
        val versionName: String,
        val versionCode: Long,
        /** 安装来源包名（商店/侧载），读不到为空。 */
        val installer: String,
        /** APK 文件大小（字节），读不到为 -1。 */
        val sizeBytes: Long,
        val systemApp: Boolean,
        /** 申请的权限（manifest 声明）。 */
        val permissions: Set<String>,
        /** 已授予的权限（申请中已给的）。 */
        val granted: Set<String>
    )

    data class Snapshot(
        val id: String, val at: Long,
        /** 可见范围说明（拍快照时系统让看到多少）。 */
        val scopeNote: String,
        val apps: List<AppEntry>
    )

    data class Diff(
        val added: List<AppEntry>,
        val removed: List<AppEntry>,
        /** (旧, 新) 版本变化，含升级与降级。 */
        val versionChanged: List<Pair<AppEntry, AppEntry>>,
        /** (新条目, 新增权限, 移除权限, 新授予, 撤销授予)。 */
        val permissionChanged:
            List<PermissionChange>
    )

    data class PermissionChange(
        val app: AppEntry,
        val addedPerms: Set<String>,
        val removedPerms: Set<String>,
        val newlyGranted: Set<String>,
        val revoked: Set<String>
    )

    /* ---------- 纯逻辑（单测可直跑） ---------- */

    fun diff(old: List<AppEntry>, new: List<AppEntry>): Diff {
        val oldBy = old.associateBy { it.pkg }
        val newBy = new.associateBy { it.pkg }
        val added = new.filter { it.pkg !in oldBy }
            .sortedBy { it.pkg }
        val removed = old.filter { it.pkg !in newBy }
            .sortedBy { it.pkg }
        val versionChanged = mutableListOf<Pair<AppEntry, AppEntry>>()
        val permChanged = mutableListOf<PermissionChange>()
        for (n in new.sortedBy { it.pkg }) {
            val o = oldBy[n.pkg] ?: continue
            if (o.versionCode != n.versionCode ||
                o.versionName != n.versionName)
                versionChanged += o to n
            val ap = n.permissions - o.permissions
            val rp = o.permissions - n.permissions
            val ng = n.granted - o.granted
            val rv = o.granted - n.granted
            if (ap.isNotEmpty() || rp.isNotEmpty() ||
                ng.isNotEmpty() || rv.isNotEmpty())
                permChanged += PermissionChange(n, ap, rp, ng, rv)
        }
        return Diff(added, removed, versionChanged, permChanged)
    }

    fun entryToJson(e: AppEntry): JSONObject = JSONObject()
        .put("pkg", e.pkg)
        .put("label", e.label)
        .put("versionName", e.versionName)
        .put("versionCode", e.versionCode)
        .put("installer", e.installer)
        .put("sizeBytes", e.sizeBytes)
        .put("systemApp", e.systemApp)
        .put("permissions", JSONArray(e.permissions.sorted()))
        .put("granted", JSONArray(e.granted.sorted()))

    fun entryFromJson(o: JSONObject): AppEntry? {
        val pkg = o.optString("pkg").trim()
        if (pkg.isEmpty()) return null
        fun strSet(key: String): Set<String> {
            val arr = o.optJSONArray(key) ?: return emptySet()
            return (0 until arr.length())
                .mapNotNull { arr.optString(it).trim()
                    .takeIf { s -> s.isNotEmpty() } }
                .toSet()
        }
        return AppEntry(
            pkg = pkg,
            label = o.optString("label"),
            versionName = o.optString("versionName"),
            versionCode = o.optLong("versionCode", 0L),
            installer = o.optString("installer"),
            sizeBytes = o.optLong("sizeBytes", -1L),
            systemApp = o.optBoolean("systemApp", false),
            permissions = strSet("permissions"),
            granted = strSet("granted"))
    }

    fun snapshotToJson(s: Snapshot): JSONObject = JSONObject()
        .put("id", s.id)
        .put("at", s.at)
        .put("scopeNote", s.scopeNote)
        .put("apps", JSONArray().also { arr ->
            s.apps.forEach { arr.put(entryToJson(it)) }
        })

    fun snapshotFromJson(o: JSONObject): Snapshot? {
        val arr = o.optJSONArray("apps") ?: return null
        val apps = (0 until arr.length()).mapNotNull {
            arr.optJSONObject(it)?.let(::entryFromJson)
        }
        return Snapshot(
            id = o.optString("id"),
            at = o.optLong("at", 0L),
            scopeNote = o.optString("scopeNote"),
            apps = apps)
    }

    /** 对比结果文字：计数精确，关注应用的变化加 ★ 标出。 */
    fun formatDiff(d: Diff, watch: Set<String>,
                   oldScope: String, newScope: String): String {
        fun star(pkg: String) = if (pkg in watch) "★" else ""
        fun name(e: AppEntry) =
            star(e.pkg) + e.label.ifBlank { e.pkg } +
                "（" + e.pkg + "）"
        val sb = StringBuilder()
        sb.append("对比完成：新增 ").append(d.added.size)
            .append("，消失 ").append(d.removed.size)
            .append("，版本变化 ").append(d.versionChanged.size)
            .append("，权限变化 ")
            .append(d.permissionChanged.size).append("。")
        sb.append("\n可见范围：旧快照 ").append(oldScope)
            .append("；现在 ").append(newScope)
            .append("。「消失」是现在看不到（卸载或系统不再" +
                "让本应用看到），不等于断定已卸载。")
        if (d.added.isNotEmpty()) {
            sb.append("\n新增：")
            d.added.take(30).forEach {
                sb.append("\n+ ").append(name(it)).append(" ")
                    .append(it.versionName)
                    .append(if (it.installer.isNotBlank())
                        "，来源 " + it.installer else "，来源未知")
            }
            if (d.added.size > 30) sb.append("\n…其余 ")
                .append(d.added.size - 30).append(" 个没列")
        }
        if (d.removed.isNotEmpty()) {
            sb.append("\n消失：")
            d.removed.take(30).forEach {
                sb.append("\n- ").append(name(it)).append(" ")
                    .append(it.versionName)
            }
            if (d.removed.size > 30) sb.append("\n…其余 ")
                .append(d.removed.size - 30).append(" 个没列")
        }
        if (d.versionChanged.isNotEmpty()) {
            sb.append("\n版本变化：")
            d.versionChanged.take(30).forEach { (o, n) ->
                val dir = when {
                    n.versionCode > o.versionCode -> "升级"
                    n.versionCode < o.versionCode -> "降级"
                    else -> "版本名变化"
                }
                sb.append("\n~ ").append(name(n)).append(" ")
                    .append(o.versionName).append(" → ")
                    .append(n.versionName).append("（")
                    .append(dir).append("）")
            }
            if (d.versionChanged.size > 30) sb.append("\n…其余 ")
                .append(d.versionChanged.size - 30).append(" 个没列")
        }
        if (d.permissionChanged.isNotEmpty()) {
            sb.append("\n权限变化：")
            d.permissionChanged.take(30).forEach { c ->
                sb.append("\n! ").append(name(c.app))
                if (c.addedPerms.isNotEmpty()) sb.append(
                    "\n  新增申请：" +
                        c.addedPerms.sorted().joinToString("、") {
                            shortPerm(it) })
                if (c.removedPerms.isNotEmpty()) sb.append(
                    "\n  不再申请：" +
                        c.removedPerms.sorted().joinToString("、") {
                            shortPerm(it) })
                if (c.newlyGranted.isNotEmpty()) sb.append(
                    "\n  新授予：" +
                        c.newlyGranted.sorted().joinToString("、") {
                            shortPerm(it) })
                if (c.revoked.isNotEmpty()) sb.append(
                    "\n  已撤销：" +
                        c.revoked.sorted().joinToString("、") {
                            shortPerm(it) })
            }
            if (d.permissionChanged.size > 30) sb.append("\n…其余 ")
                .append(d.permissionChanged.size - 30).append(" 个没列")
        }
        if (watch.isNotEmpty()) {
            val hit = (d.added + d.removed +
                d.versionChanged.map { it.second } +
                d.permissionChanged.map { it.app })
                .map { it.pkg }.toSet().intersect(watch)
            sb.append("\n关注清单 ").append(watch.size)
                .append(" 个，其中 ").append(hit.size)
                .append(" 个有变化（★标记）")
                .append(if (hit.isEmpty()) ""
                    else "：" + hit.sorted().joinToString("、"))
        }
        return sb.toString()
    }

    private fun shortPerm(p: String): String =
        p.removePrefix("android.permission.")

    /* ---------- 关注清单（查重合并） ---------- */

    data class WatchItem(val pkg: String, val label: String,
                         val note: String, val addedAt: Long)

    data class MergeResult(
        val merged: List<WatchItem>,
        val added: Int, val duplicates: Int, val invalid: Int)

    /**
     * 导入合并：按包名查重，已有的保留原条目（不覆盖
     * 本地备注），新的加入；包名不合法的计数跳过。
     */
    fun mergeWatch(existing: List<WatchItem>,
                   incoming: List<WatchItem>): MergeResult {
        val byPkg = LinkedHashMap<String, WatchItem>()
        existing.forEach { byPkg[it.pkg] = it }
        var added = 0
        var dup = 0
        var invalid = 0
        for (item in incoming) {
            val pkg = item.pkg.trim()
            if (!validPackageName(pkg)) { invalid++; continue }
            if (pkg in byPkg) { dup++; continue }
            if (byPkg.size >= MAX_WATCH) { invalid++; continue }
            byPkg[pkg] = item.copy(pkg = pkg)
            added++
        }
        return MergeResult(byPkg.values.toList(), added, dup,
            invalid)
    }

    fun validPackageName(pkg: String): Boolean =
        pkg.matches(cachedRegexAppSnapshotWatch1)

    fun watchToPayload(items: List<WatchItem>): JSONObject =
        JSONObject().put("items", JSONArray().also { arr ->
            items.forEach {
                arr.put(JSONObject()
                    .put("pkg", it.pkg)
                    .put("label", it.label)
                    .put("note", it.note)
                    .put("addedAt", it.addedAt))
            }
        })

    /** 从 payload/裸 JSON 里读关注条目，读不出返回 null。 */
    fun watchFromPayload(o: JSONObject): List<WatchItem>? {
        val arr = o.optJSONArray("items")
            ?: o.optJSONArray("watch")
            ?: o.optJSONArray("apps") ?: return null
        return (0 until arr.length()).mapNotNull { i ->
            val item = arr.optJSONObject(i)
            if (item != null) {
                val pkg = item.optString("pkg")
                    .ifBlank { item.optString("package") }
                    .ifBlank { item.optString("packageName") }
                    .trim()
                if (pkg.isEmpty()) null
                else WatchItem(pkg, item.optString("label"),
                    item.optString("note"),
                    item.optLong("addedAt", 0L))
            } else {
                // 裸字符串数组 ["com.example.app", …] 也认
                arr.optString(i).trim().takeIf { it.isNotEmpty() }
                    ?.let { WatchItem(it, "", "", 0L) }
            }
        }
    }

    /* ---------- 本机采集与存取 ---------- */

    private fun snapDir(ctx: Context) =
        File(ctx.filesDir, "ap1-app-snapshots").apply { mkdirs() }

    private fun scopeNote(count: Int): String =
        "系统让本应用看到 " + count + " 个应用" +
            "（清单已声明 QUERY_ALL_PACKAGES，Android 11+ " +
            "包可见性下仍以系统实际返回为准）"

    /** 采集当前可见应用清单。 */
    fun collect(ctx: Context): Snapshot {
        val pm = ctx.packageManager
        val packages: List<PackageInfo> = runCatching {
            @Suppress("DEPRECATION")
            pm.getInstalledPackages(PackageManager.GET_PERMISSIONS)
        }.getOrDefault(emptyList())
        val apps = packages.mapNotNull { pi ->
            val ai = pi.applicationInfo ?: return@mapNotNull null
            val requested = pi.requestedPermissions
                ?.toList().orEmpty()
            val flags = pi.requestedPermissionsFlags
            val granted = requested.filterIndexed { i, _ ->
                flags != null && i < flags.size &&
                    (flags[i] and
                        PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0
            }.toSet()
            val installer = runCatching {
                if (Build.VERSION.SDK_INT >= 30)
                    pm.getInstallSourceInfo(pi.packageName)
                        .installingPackageName.orEmpty()
                else @Suppress("DEPRECATION")
                    pm.getInstallerPackageName(pi.packageName)
                        .orEmpty()
            }.getOrDefault("")
            val size = runCatching {
                File(ai.sourceDir).length()
            }.getOrDefault(-1L)
            AppEntry(
                pkg = pi.packageName,
                label = runCatching {
                    pm.getApplicationLabel(ai).toString()
                }.getOrDefault(pi.packageName),
                versionName = pi.versionName.orEmpty(),
                versionCode = if (Build.VERSION.SDK_INT >= 28)
                    pi.longVersionCode
                else @Suppress("DEPRECATION")
                    pi.versionCode.toLong(),
                installer = installer,
                sizeBytes = size,
                systemApp = (ai.flags and
                    ApplicationInfo.FLAG_SYSTEM) != 0,
                permissions = requested.toSet(),
                granted = granted)
        }.sortedBy { it.pkg }
        val id = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.CHINA)
            .format(Date())
        return Snapshot(id, System.currentTimeMillis(),
            scopeNote(apps.size), apps)
    }

    fun saveSnapshot(ctx: Context, snap: Snapshot): File? {
        val dir = snapDir(ctx)
        var file = File(dir, snap.id + ".json")
        var n = 2
        while (file.exists()) {
            file = File(dir, snap.id + "-" + n + ".json"); n++
        }
        return try {
            file.writeText(snapshotToJson(snap).toString(),
                Charsets.UTF_8)
            // 只留最近 MAX_SNAPSHOTS 份
            dir.listFiles()?.filter { it.name.endsWith(".json") }
                ?.sortedByDescending { it.lastModified() }
                ?.drop(MAX_SNAPSHOTS)
                ?.forEach { it.delete() }
            file
        } catch (_: Exception) { null }
    }

    fun listSnapshots(ctx: Context): List<File> =
        snapDir(ctx).listFiles()
            ?.filter { it.name.endsWith(".json") }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()

    fun loadSnapshot(file: File): Snapshot? = runCatching {
        snapshotFromJson(JSONObject(
            file.readText(Charsets.UTF_8)))
    }.getOrNull()

    /* 关注清单存 lite 偏好（与 Ap1State 同一文件） */

    fun loadWatch(ctx: Context): List<WatchItem> {
        val arr = Ap1State.jsonArray(ctx, "ap1_app_watchlist")
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val pkg = o.optString("pkg").trim()
            if (pkg.isEmpty()) null
            else WatchItem(pkg, o.optString("label"),
                o.optString("note"), o.optLong("addedAt", 0L))
        }
    }

    fun saveWatch(ctx: Context, items: List<WatchItem>): Boolean {
        val arr = JSONArray()
        items.forEach {
            arr.put(JSONObject().put("pkg", it.pkg)
                .put("label", it.label).put("note", it.note)
                .put("addedAt", it.addedAt))
        }
        return Ap1State.saveJsonArray(ctx, "ap1_app_watchlist", arr)
    }
}

/**
 * 应用快照与关注工具：挂现有「应用管理」插件包。
 * 说法：应用快照 保存 / 应用快照 对比 / 应用快照 列出；
 * 关注应用 添加 包名或应用名 / 删除 / 列出 / 导出 / 导入 路径。
 */
internal fun appSnapshotWatchTool() = Ap1Tool(
    "应用快照与关注", "app_snapshot_watch",
    "应用分析：拍已装应用快照（包名/版本/权限/来源/大小）并与" +
        "现在对比新增/消失/升级/权限变化；关注应用订阅清单增删" +
        "与 JSON 导入导出（备份信封查重合并）。例：" +
        "「应用快照 保存」「应用快照 对比」「关注应用 添加 微信」" +
        "「关注应用 导出」「关注应用 导入 Download/关注清单.json」",
    listOf("应用快照", "应用分析", "关注应用", "关注清单",
        "订阅清单"),
    Risk.SAFE, contentBody = true
) { ctx, text ->
    val t = text.trim()
    when {
        "关注" in t || "订阅清单" in t ->
            watchAction(ctx, t)
        listOf("列出", "有哪些", "清单").any { it in t } &&
            "对比" !in t -> {
            val snaps = AppSnapshotWatch.listSnapshots(ctx)
            if (snaps.isEmpty()) ToolResult(true,
                "还没有应用快照。说「应用快照 保存」拍第一份，" +
                    "过段时间再说「应用快照 对比」看变化")
            else ToolResult(true,
                "应用快照共 " + snaps.size + " 份（最近在前）：\n" +
                    snaps.joinToString("\n") { f ->
                        val s = AppSnapshotWatch.loadSnapshot(f)
                        "- " + f.name.removeSuffix(".json") +
                            " · " + (s?.apps?.size ?: 0) + " 个应用"
                    } + "\n说「应用快照 对比」拿最新一份和现在比")
        }
        "对比" in t || "比较" in t || "变化" in t -> {
            val snaps = AppSnapshotWatch.listSnapshots(ctx)
            // 可指定快照号：文本里带哪份的 id 就用哪份
            val picked = snaps.firstOrNull {
                it.name.removeSuffix(".json") in t
            } ?: snaps.firstOrNull()
            if (picked == null) ToolResult(false,
                "还没有应用快照，没法对比。先说「应用快照 保存」")
            else {
                val old = AppSnapshotWatch.loadSnapshot(picked)
                if (old == null) ToolResult(false,
                    "快照「" + picked.name + "」读不出来，未对比")
                else {
                    val now = AppSnapshotWatch.collect(ctx)
                    val watch = AppSnapshotWatch.loadWatch(ctx)
                        .map { it.pkg }.toSet()
                    ToolResult(true,
                        "与快照 " + picked.name.removeSuffix(".json") +
                            " 对比：\n" +
                            AppSnapshotWatch.formatDiff(
                                AppSnapshotWatch.diff(
                                    old.apps, now.apps),
                                watch, old.scopeNote, now.scopeNote))
                }
            }
        }
        else -> {
            // 默认动作：拍一份新快照
            val snap = AppSnapshotWatch.collect(ctx)
            if (snap.apps.isEmpty()) ToolResult(false,
                "系统没让本应用看到任何应用，快照未保存" +
                    "（检查包可见性权限）")
            else {
                val file = AppSnapshotWatch.saveSnapshot(ctx, snap)
                if (file == null) ToolResult(false,
                    "应用快照保存失败，未保存")
                else {
                    val back = AppSnapshotWatch.loadSnapshot(file)
                    if (back == null ||
                        back.apps.size != snap.apps.size)
                        ToolResult(false,
                            "快照写完回读核对不上，未确认保存")
                    else ToolResult(true,
                        "已保存应用快照 " +
                            file.name.removeSuffix(".json") +
                            "：" + snap.apps.size + " 个应用（" +
                            snap.apps.count { !it.systemApp } +
                            " 个用户应用、" +
                            snap.apps.count { it.systemApp } +
                            " 个系统应用）。" + snap.scopeNote +
                            "。过段时间说「应用快照 对比」看变化")
                }
            }
        }
    }
}

private fun watchAction(ctx: Context, t: String): ToolResult {
    val items = AppSnapshotWatch.loadWatch(ctx)
    return when {
        "导出" in t -> {
            val dir = Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS)
            val file = File(dir, "关注清单.json")
            val envelope = JsonEnvelope.seal(
                AppSnapshotWatch.WATCH_KIND,
                AppSnapshotWatch.watchToPayload(items))
            try {
                AtomicFileStore.writeText(file, envelope,
                    AtomicFileStore.Options(rethrow = true))
                val back = file.readText(Charsets.UTF_8)
                if (back == envelope) ToolResult(true,
                    "关注清单已导出到 Download/关注清单.json（" +
                        items.size + " 个，带备份信封完整性校验）")
                else ToolResult(false,
                    "导出后回读核对不上，未确认导出")
            } catch (e: Exception) {
                ToolResult(false, "导出失败，未导出：" +
                    (e.message ?: "写入出错"))
            }
        }
        "导入" in t -> {
            val path = ap1PathInText(t)
            val file = path?.let { ap1StorageFile(it) }
                ?: cachedRegexAppSnapshotWatch2
                    .find(t)?.value?.let { ap1FindByName(ctx, it) }
            when {
                file == null || !file.isFile -> ToolResult(false,
                    "没找到要导入的清单文件，未导入。" +
                        "例：「关注应用 导入 Download/关注清单.json」")
                file.length() > 1024 * 1024 -> ToolResult(false,
                    "清单文件超过 1MB，未导入")
                else -> {
                    val raw = runCatching {
                        file.readText(Charsets.UTF_8)
                    }.getOrNull()
                    if (raw == null) ToolResult(false,
                        "清单文件读不出来，未导入")
                    else importWatch(ctx, items, raw)
                }
            }
        }
        listOf("删除", "移除", "取消关注").any { it in t } -> {
            val hit = items.firstOrNull {
                it.pkg in t || (it.label.isNotBlank() &&
                    it.label in t)
            }
            if (hit == null) ToolResult(false,
                "关注清单里没找到这个应用，未删除")
            else {
                val next = items.filter { it.pkg != hit.pkg }
                if (AppSnapshotWatch.saveWatch(ctx, next))
                    ToolResult(true, "已取消关注「" +
                        hit.label.ifBlank { hit.pkg } + "」（" +
                        hit.pkg + "），清单还剩 " + next.size + " 个")
                else ToolResult(false, "保存失败，未删除")
            }
        }
        listOf("列出", "查看", "有哪些", "清单").any { it in t } &&
            "添加" !in t && "关注应用 添加" !in t -> {
            if (items.isEmpty()) ToolResult(true,
                "关注清单是空的。说「关注应用 添加 微信」" +
                    "或「关注应用 添加 com.tencent.mm」添加")
            else ToolResult(true,
                "关注应用共 " + items.size + " 个：\n" +
                    items.joinToString("\n") {
                        "- " + it.label.ifBlank { it.pkg } +
                            "（" + it.pkg + "）" +
                            if (it.note.isNotBlank())
                                "：" + it.note else ""
                    })
        }
        else -> {
            // 添加：包名直给，或按应用名在可见清单里找
            var arg = t
            for (p in listOf("关注应用", "关注清单", "订阅清单",
                "添加", "加入", "订阅", "关注"))
                arg = arg.replace(p, " ")
            arg = arg.trim().trim('：', ':', '「', '」', ' ')
            if (arg.isEmpty()) ToolResult(false,
                "没说清关注哪个应用。例：「关注应用 添加 微信」")
            else {
                val pkgDirect = cachedRegexAppSnapshotWatch3.find(arg)?.value
                val resolved: Pair<String, String>? =
                    if (pkgDirect != null) pkgDirect to ""
                    else {
                        val now = AppSnapshotWatch.collect(ctx)
                        val hits = now.apps.filter {
                            arg in it.label || it.label in arg
                        }
                        if (hits.size == 1)
                            hits[0].pkg to hits[0].label
                        else null
                    }
                if (resolved == null) ToolResult(false,
                    "在系统让本应用看到的应用里没唯一找到「" +
                        arg + "」，未添加；直接给包名最准，" +
                        "如「关注应用 添加 com.tencent.mm」")
                else {
                    val (pkg, label) = resolved
                    val merged = AppSnapshotWatch.mergeWatch(
                        items, listOf(AppSnapshotWatch.WatchItem(
                            pkg, label, "",
                            System.currentTimeMillis())))
                    when {
                        merged.added == 0 -> ToolResult(true,
                            "「" + label.ifBlank { pkg } +
                                "」已经在关注清单里了，没重复添加")
                        AppSnapshotWatch.saveWatch(
                            ctx, merged.merged) ->
                            ToolResult(true,
                                "已关注「" +
                                    label.ifBlank { pkg } +
                                    "」（" + pkg + "），清单共 " +
                                    merged.merged.size +
                                    " 个；应用快照对比时它的变化" +
                                    "会用 ★ 标出")
                        else -> ToolResult(false,
                            "保存失败，未添加")
                    }
                }
            }
        }
    }
}

private fun importWatch(
    ctx: Context,
    existing: List<AppSnapshotWatch.WatchItem>,
    raw: String
): ToolResult {
    val incoming: List<AppSnapshotWatch.WatchItem>
    val integrityNote: String
    if (JsonEnvelope.looksLikeEnvelope(
            raw, AppSnapshotWatch.WATCH_KIND)) {
        val opened = JsonEnvelope.open(
            raw, AppSnapshotWatch.WATCH_KIND)
        val payload = opened.payload
            ?: return ToolResult(false,
                "导入失败，未导入：" + opened.error)
        incoming = AppSnapshotWatch.watchFromPayload(payload)
            ?: return ToolResult(false,
                "信封里没有关注条目，未导入")
        integrityNote = if (opened.shaVerified)
            "完整性校验通过"
        else "旧信封没有校验字段，未做 SHA-256 校验"
    } else {
        // 裸 JSON：对象或数组都认，明说未校验
        val obj = runCatching {
            val trimmed = raw.trim()
            if (trimmed.startsWith("["))
                JSONObject().put("items", JSONArray(trimmed))
            else JSONObject(trimmed)
        }.getOrNull() ?: return ToolResult(false,
            "清单文件不是 JSON，未导入")
        incoming = AppSnapshotWatch.watchFromPayload(obj)
            ?: return ToolResult(false,
                "JSON 里没找到关注条目（要 items 数组），未导入")
        integrityNote = "裸 JSON 无备份信封，未做完整性校验"
    }
    val merged = AppSnapshotWatch.mergeWatch(existing, incoming)
    if (!AppSnapshotWatch.saveWatch(ctx, merged.merged))
        return ToolResult(false, "导入保存失败，未导入")
    return ToolResult(true,
        "关注清单导入合并完成（" + integrityNote + "）：文件里 " +
            incoming.size + " 条，新增 " + merged.added +
            "，重复跳过 " + merged.duplicates +
            "，不合法跳过 " + merged.invalid +
            "；清单现在共 " + merged.merged.size + " 个")
}
