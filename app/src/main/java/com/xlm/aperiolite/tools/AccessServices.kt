package com.xlm.aperiolite.tools

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.graphics.Path
import android.graphics.Rect
import android.accessibilityservice.GestureDescription
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.xlm.aperiolite.core.AppExecutors
import com.xlm.aperiolite.core.ServiceGuard
import com.xlm.aperiolite.data.Store
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 小窗选窗纯逻辑（可单测）：候选窗口排序、位置说法、
 * 同名多处时右侧竖排优先。2026-12-21 现场：抖音小窗+
 * 外部应用前台时只读活动窗口读不到抖音，改遍历全部窗口。
 */
internal object WindowPickLogic {
    data class Win(
        val pkg: String, val area: Long, val active: Boolean,
        val connected: Boolean
    )

    /** 已接入应用优先，其次活动窗口，再按面积大到小。 */
    fun order(wins: List<Win>): List<Win> = wins.sortedWith(
        compareByDescending<Win> { it.connected }
            .thenByDescending { it.active }
            .thenByDescending { it.area })

    /** 坐标位置说法：右下/右侧/左上/中间等，给人选。 */
    fun positionLabel(cx: Int, cy: Int, w: Int, h: Int): String {
        if (w <= 0 || h <= 0) return "位置不明"
        val x = when {
            cx > w * 3 / 4 -> "右"
            cx < w / 4 -> "左"
            else -> "中"
        }
        val y = when {
            cy > h * 3 / 4 -> "下"
            cy < h / 4 -> "上"
            else -> ""
        }
        return when {
            x == "中" && y.isEmpty() -> "中间"
            y.isEmpty() -> x + "侧"
            x == "中" -> y + "方"
            else -> x + y
        }
    }

    /**
     * 同名多处消歧：恰好一个在右侧竖排（抖音评论/点赞那种
     * 右边一列，x 在右四分之一、y 在中下段）就选它；
     * 否则返回 -1 不猜，调用方报位置让人选。
     */
    fun railPick(points: List<Pair<Int, Int>>, w: Int, h: Int): Int {
        if (w <= 0 || h <= 0) return -1
        val rail = points.indices.filter { i ->
            val (cx, cy) = points[i]
            cx > w * 3 / 4 && cy > h * 3 / 10 && cy < h * 9 / 10
        }
        return if (rail.size == 1) rail[0] else -1
    }
}

/**
 * 无障碍服务：用户在系统设置里开启后，记录当前前台应用，
 * 供办事通道读屏/代点时判断界面。没开启就不运行，不假装可用。
 */
class ApAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() {
        ServiceGuard.installCrashLog(this)
        running = true
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        ServiceGuard.guardUnit("AccessServices") {
            onAccessibilityEventInner(event)
        }
    }

    private fun onAccessibilityEventInner(
        event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString() ?: return
        if (pkg.isEmpty()) return
        eventCount++
        // 前台包名只认窗口切换事件：内容变化事件来自输入法/
        // 系统界面时也会报包名，拿它当前台会误判应用没打开
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            pkg != "com.android.systemui") {
            lastPackage = pkg
            lastPackageAt = System.currentTimeMillis()
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        running = false
        if (instance === this) instance = null
        ServiceGuard.guardUnit("AccessServices") { super.onDestroy() }
    }

    /** 一个候选窗口：根节点+包名+显示名（已接入应用用接入名）。 */
    private data class Cand(
        val root: AccessibilityNodeInfo, val pkg: String,
        val label: String, val active: Boolean
    )

    /**
     * 全部可交互应用窗口，按 WindowPickLogic 排序：
     * 已接入应用（抖音/微信小窗）优先，其次活动窗口，
     * 再面积大的。排除自家、系统界面；输入法窗口类型
     * 不是 TYPE_APPLICATION 天然排除。拿不到窗口列表
     * （旧系统/没开 flagRetrieveInteractiveWindows）退回
     * 活动窗口，不假装读到了小窗。
     */
    private fun candidateWindows(): List<Cand> {
        val connected = runCatching {
            Store(applicationContext).loadConnectedApps()
                .associate { it.pkg to it.label }
        }.getOrDefault(emptyMap())
        val wins = runCatching { windows }.getOrDefault(emptyList())
        val raw = mutableListOf<Pair<WindowPickLogic.Win, Cand>>()
        for (w in wins) {
            if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION)
                continue
            val root = runCatching { w.root }.getOrNull() ?: continue
            val pkg = root.packageName?.toString().orEmpty()
            if (pkg.isEmpty() || pkg == packageName ||
                pkg == "com.android.systemui") continue
            val b = Rect(); w.getBoundsInScreen(b)
            val area = b.width().toLong() * b.height().toLong()
            raw += WindowPickLogic.Win(
                pkg, area, w.isActive, pkg in connected) to
                Cand(root, pkg, connected[pkg] ?: pkg, w.isActive)
        }
        if (raw.isEmpty()) {
            val root = rootInActiveWindow ?: return emptyList()
            val pkg = root.packageName?.toString().orEmpty()
            return listOf(Cand(root, pkg,
                connected[pkg] ?: pkg, true))
        }
        val ordered = WindowPickLogic.order(raw.map { it.first })
        val byPkg = raw.groupBy { it.first.pkg }
            .mapValues { ArrayDeque(it.value) }
        return ordered.map { byPkg.getValue(it.pkg).removeFirst().second }
    }

    /**
     * 读当前屏幕可见文字（去重、限量），没开无障碍返回空。
     * 读排序第一的窗口（已接入应用小窗优先于外部应用前台），
     * 首行标明来自哪个应用，不混。只收用户真看得见的节点
     * 文字；截断（条数/单条长度/遍历预算）必须在结果里
     * 明说，不拿前 80 条冒充整屏。
     */
    fun screenText(): List<String> {
        val cand = candidateWindows().firstOrNull()
            ?: return emptyList()
        val root = cand.root
        val out = linkedSetOf<String>()
        var budget = 2000
        var truncated = false
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 40) return
            if (budget-- <= 0) { truncated = true; return }
            // 节点已失效（界面刚切换）逐个跳过，不崩读屏调用方
            val visible = runCatching { n.isVisibleToUser }
                .getOrDefault(false)
            if (visible) {
                listOf(n.text, n.contentDescription).forEach { v ->
                    val t = v?.toString()?.trim().orEmpty()
                    if (t.isEmpty()) return@forEach
                    if (t.length > 120) truncated = true
                    val item = t.take(120)
                    if (item !in out) {
                        if (out.size >= 80) truncated = true else out += item
                    }
                }
            }
            val kidsN = runCatching { n.childCount }
                .getOrDefault(0)
            for (i in 0 until kidsN) {
                walk(runCatching { n.getChild(i) }.getOrNull(),
                    depth + 1)
            }
        }
        walk(root, 0)
        val lines = out.toList()
        if (lines.isEmpty()) return lines
        val head = if (cand.label.isNotBlank())
            listOf("（来自「" + cand.label + "」窗口）") else emptyList()
        return head + if (truncated)
            lines + "…（屏幕文字太多，只显示前 ${lines.size} 条，单条最长 120 字）"
        else lines
    }

    /**
     * 按文字点击，返回 null=已确认界面有变化，字符串=没点成的原因。
     * 子串命中不再取第一个就点：先全等、后包含；只认用户看得见、
     * 在屏幕内、可用（enabled）的目标；同档多个不同位置不猜，
     * 明说有几个。performAction 返回 true 只是请求被接受，
     * 还要等界面真有变化（窗口/前台包/可见文字变了）才算点成，
     * 没变化明说没确认生效，不假报已点击。
     */
    fun clickTextDetailed(target: String): String? {
        val cands = candidateWindows()
        if (cands.isEmpty()) return "无障碍读不到当前窗口，未点击"
        val q = target.trim()
        if (q.isEmpty()) return "还差要点什么，告诉我点哪个就行，未点击"
        val dm = resources.displayMetrics
        val screen = Rect(0, 0, dm.widthPixels, dm.heightPixels)
        // (是否全等, 可点祖先或 null, 点击位置)
        val hits = mutableListOf<Triple<Boolean, AccessibilityNodeInfo?, Rect>>()
        var budget = 2000
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 40 || budget-- <= 0) return
            val labels = listOf(n.text, n.contentDescription)
                .map { it?.toString()?.trim().orEmpty() }.filter { it.isNotEmpty() }
            val exact = labels.any { it == q }
            if ((exact || labels.any { q in it }) && n.isVisibleToUser) {
                val r = Rect(); n.getBoundsInScreen(r)
                if (!r.isEmpty && Rect.intersects(r, screen)) {
                    var cur: AccessibilityNodeInfo? = n
                    var clickable: AccessibilityNodeInfo? = null
                    while (cur != null) {
                        if (cur.isClickable && cur.isEnabled &&
                            cur.isVisibleToUser) { clickable = cur; break }
                        cur = cur.parent
                    }
                    val cr = Rect()
                    clickable?.getBoundsInScreen(cr)
                    hits += Triple(exact, clickable,
                        if (!cr.isEmpty && Rect.intersects(cr, screen)) cr else r)
                }
            }
            val kidsN = runCatching { n.childCount }
                .getOrDefault(0)
            for (i in 0 until kidsN) {
                walk(runCatching { n.getChild(i) }.getOrNull(),
                    depth + 1)
            }
        }
        // 逐窗找：第一个有命中的窗口为准（已接入小窗优先），
        // 不把 Muse 聊天里的同名文字和抖音的混在一起数
        var hitActive = true
        for (cand in cands) {
            hits.clear(); budget = 2000
            walk(cand.root, 0)
            if (hits.isNotEmpty()) { hitActive = cand.active; break }
        }
        if (hits.isEmpty()) return "当前屏幕没找到看得见的「$q」，未点击"
        val best = hits.filter { it.first }.ifEmpty { hits }
        // 同一位置的父子节点算一个目标；不同位置多个先看
        // 右侧竖排（评论图标那种）恰好一个就点它，还分不清
        // 报各处位置让人选，不猜
        val targets = best.distinctBy {
            it.third.centerX() / 8 to it.third.centerY() / 8 }
        val picked = if (targets.size == 1) targets[0] else {
            val rail = WindowPickLogic.railPick(
                targets.map { it.third.centerX() to it.third.centerY() },
                dm.widthPixels, dm.heightPixels)
            if (rail >= 0) targets[rail] else return "当前屏幕有 " +
                "${targets.size} 处都像「$q」（" + targets.joinToString("、") {
                    WindowPickLogic.positionLabel(
                        it.third.centerX(), it.third.centerY(),
                        dm.widthPixels, dm.heightPixels)
                } + "），分不清点哪个，未点击，告诉我是哪个位置的就行"
        }
        val (_, clickable, bounds) = picked
        val before = screenFingerprint()
        // 非活动小窗 performAction 常被系统吞，优先坐标手势点
        val dispatched = if (!hitActive)
            tap(bounds.centerX().toFloat(), bounds.centerY().toFloat())
        else clickable?.performAction(
            AccessibilityNodeInfo.ACTION_CLICK) == true ||
            tap(bounds.centerX().toFloat(), bounds.centerY().toFloat())
        if (!dispatched) return "点击「$q」没发出去，未点击"
        // 主线程调用不能睡等（虚拟屏等入口）；派发成功只能算发出
        if (Looper.myLooper() == Looper.getMainLooper())
            return "点击「$q」已发出，但没确认界面变化"
        val deadline = System.currentTimeMillis() + 600
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(80)
            if (screenFingerprint() != before) return null
        }
        return "已发出点击「$q」，但界面没变化，没确认生效"
    }

    /** 界面指纹：窗口+前台包+可见文字，判断点击后真有没有变化。 */
    private fun screenFingerprint(): String =
        candidateWindows().joinToString("|") { c ->
            c.pkg + ":" + runCatching {
                c.root.windowId.toString()
            }.getOrDefault("")
        } + "|" + lastPackage + "|" +
            screenText().joinToString("\n")

    fun clickText(target: String): Boolean = clickTextDetailed(target) == null

    // 手势回调专用线程：调用方可能在主线程（虚拟屏），
    // 回调若投主线程又在主线程等它就死等到超时
    private val gestureHandler: Handler get() = companionGestureHandler

    /**
     * 真等手势完成回调：dispatchGesture 返回 true 只是派发成功，
     * 被系统取消/超时都不算做成。等不到完成明说失败。
     */
    private fun dispatchAndWait(path: Path, durationMs: Long): Boolean {
        val latch = CountDownLatch(1)
        var completed = false
        val sent = dispatchGesture(
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(
                    path, 0, durationMs)).build(),
            object : GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) {
                    completed = true; latch.countDown()
                }
                override fun onCancelled(g: GestureDescription?) {
                    latch.countDown()
                }
            }, gestureHandler)
        if (!sent) return false
        val done = try {
            latch.await(durationMs + 1500, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt(); false
        }
        return done && completed
    }

    fun tap(x: Float, y: Float): Boolean =
        dispatchAndWait(Path().apply { moveTo(x, y) }, 80)

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float): Boolean =
        dispatchAndWait(
            Path().apply { moveTo(x1, y1); lineTo(x2, y2) }, 260)

    fun global(action: Int): Boolean = performGlobalAction(action)

    /** 圈选翻译兜底：读圈选框内界面文字（按位置排序、去重），只在本机用。 */
    fun textInBounds(area: Rect): List<String> {
        val cands = candidateWindows()
        if (cands.isEmpty()) return emptyList()
        val hits = mutableListOf<Triple<Int, Int, String>>()
        var budget = 2000
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 40 || hits.size >= 60 ||
                budget-- <= 0) return
            val r = Rect(); n.getBoundsInScreen(r)
            if (!r.isEmpty && Rect.intersects(r, area)) {
                listOf(n.text, n.contentDescription).forEach { v ->
                    val t = v?.toString()?.trim().orEmpty()
                    if (t.isNotEmpty()) hits += Triple(r.top, r.left, t.take(300))
                }
            }
            val kidsN = runCatching { n.childCount }
                .getOrDefault(0)
            for (i in 0 until kidsN) {
                walk(runCatching { n.getChild(i) }.getOrNull(),
                    depth + 1)
            }
        }
        // 圈选框可能圈的是小窗：全部候选窗口都扫，按位置合并
        for (cand in cands) { budget = 2000; walk(cand.root, 0) }
        return hits.sortedWith(compareBy({ it.first }, { it.second }))
            .map { it.third }.distinct()
    }

    /** 长按坐标（手势等完成回调，不只派发）。 */
    fun longPress(x: Float, y: Float): Boolean =
        dispatchAndWait(Path().apply { moveTo(x, y) }, 650)

    /** 找带这段文字的可见节点范围；多个命中取文字最短的那个。 */
    fun findBounds(target: String): Rect? {
        val cands = candidateWindows()
        if (cands.isEmpty()) return null
        val q = target.trim()
        if (q.isEmpty()) return null
        var best: Pair<Int, Rect>? = null
        var budget = 2500
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 40 || budget-- <= 0) return
            val labels = listOf(n.text, n.contentDescription)
                .map { it?.toString()?.trim().orEmpty() }
                .filter { it.isNotEmpty() }
            val hit = labels.firstOrNull { it == q || q in it }
            if (hit != null) {
                val r = Rect(); n.getBoundsInScreen(r)
                if (!r.isEmpty && (best == null ||
                        hit.length < best!!.first))
                    best = hit.length to r
            }
            val kidsN = runCatching { n.childCount }
                .getOrDefault(0)
            for (i in 0 until kidsN) {
                walk(runCatching { n.getChild(i) }.getOrNull(),
                    depth + 1)
            }
        }
        for (cand in cands) {
            budget = 2500; walk(cand.root, 0)
            if (best != null) break
        }
        return best?.second
    }

    /**
     * 往当前聚焦的输入框写文字并回读核对。
     * 没聚焦输入框/写不进/回读对不上都返回 false，不假装输入成功。
     */
    fun setFocusedText(value: String): Boolean {
        // 输入焦点在活动窗口：活动窗优先，其余候选兜底
        val cands = candidateWindows()
            .sortedByDescending { it.active }
        val root = cands.firstOrNull()?.root ?: return false
        var target: AccessibilityNodeInfo? = null
        var budget = 2500
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 40 || budget-- <= 0 ||
                target != null) return
            if (n.isEditable && n.isFocused) { target = n; return }
            val kidsN = runCatching { n.childCount }
                .getOrDefault(0)
            for (i in 0 until kidsN) {
                walk(runCatching { n.getChild(i) }.getOrNull(),
                    depth + 1)
            }
        }
        for (cand in cands) {
            budget = 2500; walk(cand.root, 0)
            if (target != null) break
        }
        val node = target ?: run {
            // 没聚焦的：找唯一可见可编辑框并聚焦它
            var only: AccessibilityNodeInfo? = null
            var count = 0
            var b2 = 2500
            fun walk2(n: AccessibilityNodeInfo?, depth: Int) {
                if (n == null || depth > 40 || b2-- <= 0) return
                if (n.isEditable && n.isVisibleToUser) {
                    count++; only = n
                }
                val kids2 = runCatching { n.childCount }
                    .getOrDefault(0)
                for (i in 0 until kids2) {
                    walk2(runCatching { n.getChild(i) }
                        .getOrNull(), depth + 1)
                }
            }
            walk2(root, 0)
            if (count != 1) return false
            only?.performAction(
                AccessibilityNodeInfo.ACTION_FOCUS)
            only
        } ?: return false
        val args = android.os.Bundle()
        args.putCharSequence(
            AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
            value)
        val ok = node.performAction(
            AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (!ok) return false
        Thread.sleep(250)
        val back = node.text?.toString().orEmpty()
        return back == value || value in back
    }

    /** 当前窗口列表（标题/包名），读不到返回空。 */
    fun windowTitles(): List<String> = runCatching {
        windows.mapNotNull { w ->
            val title = w.title?.toString()?.trim().orEmpty()
            val pkg = runCatching {
                w.root?.packageName?.toString().orEmpty()
            }.getOrDefault("")
            when {
                title.isNotBlank() && pkg.isNotBlank() ->
                    title + "（" + pkg + "）"
                title.isNotBlank() -> title
                pkg.isNotBlank() -> pkg
                else -> null
            }
        }.distinct().take(20)
    }.getOrDefault(emptyList())

    /**
     * 编号看屏：把可见、可操作（可点/可输入）或带文字的元素
     * 编成 #1 #2…。同位置同名去重，上限 40 个；密码框不读
     * 内容、只报「密码框」不报文字。没无障碍/读不到返回空。
     */
    fun numberedElements(limit: Int = 40): List<NumberedElement> {
        val root = candidateWindows().firstOrNull()?.root
            ?: return emptyList()
        val dm = resources.displayMetrics
        val screen = Rect(0, 0, dm.widthPixels, dm.heightPixels)
        val out = mutableListOf<NumberedElement>()
        val seen = mutableSetOf<String>()
        var budget = 2500
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 40 || budget-- <= 0 ||
                out.size >= limit) return
            if (n.isVisibleToUser && n.isEnabled) {
                val r = Rect(); n.getBoundsInScreen(r)
                val label = when {
                    n.isPassword -> "密码框"
                    else -> listOf(n.text, n.contentDescription)
                        .map { it?.toString()?.trim().orEmpty() }
                        .firstOrNull { it.isNotEmpty() }.orEmpty()
                }
                val kind = when {
                    n.isEditable -> "输入框"
                    n.isClickable -> "可点"
                    n.isLongClickable -> "可长按"
                    else -> "文字"
                }
                val interesting = n.isClickable || n.isEditable ||
                    n.isLongClickable || label.isNotEmpty()
                if (interesting && !r.isEmpty &&
                    Rect.intersects(r, screen) &&
                    (label.isNotEmpty() || n.isEditable)) {
                    val name = label.ifEmpty { "输入框" }.take(60)
                    val key = name + "|" + (r.centerX() / 8) +
                        "|" + (r.centerY() / 8)
                    if (seen.add(key)) out += NumberedElement(
                        out.size + 1, name, kind,
                        r.centerX(), r.centerY(),
                        r.left, r.top, r.right, r.bottom,
                        WindowPickLogic.positionLabel(
                            r.centerX(), r.centerY(),
                            dm.widthPixels, dm.heightPixels))
                }
            }
            val kidsN = runCatching { n.childCount }
                .getOrDefault(0)
            for (i in 0 until kidsN) {
                walk(runCatching { n.getChild(i) }.getOrNull(),
                    depth + 1)
            }
        }
        walk(root, 0)
        return out
    }

    /**
     * 点编号元素：点之前重读界面，同名元素还在原位（容差内）
     * 才点；没了/挪了拒绝并明说，不盲点旧坐标。
     * 返回 null=已确认界面变化，字符串=没点成的原因。
     */
    fun clickNumbered(target: NumberedElement): String? {
        if (target.label == "密码框")
            return "「密码框」不代点，密码自己输，未点击"
        val now = numberedElements(limit = 80)
        val candidates = now.map { Triple(it.label, it.cx, it.cy) }
        if (!FreefallLogic.elementStillThere(
                target.label, target.cx, target.cy, candidates))
            return "「" + target.label + "」已经不在原位了" +
                "（界面变了），没点。先让我重新编号看屏"
        val before = screenFingerprint()
        if (!tap(target.cx.toFloat(), target.cy.toFloat()))
            return "点击「" + target.label + "」没发出去，未点击"
        if (Looper.myLooper() == Looper.getMainLooper())
            return "点击「" + target.label + "」已发出，但没确认界面变化"
        val deadline = System.currentTimeMillis() + 600
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(80)
            if (screenFingerprint() != before) return null
        }
        return "已发出点击「" + target.label +
            "」，但界面没变化，没确认生效"
    }

    companion object {
        // 全局共用一条回调线程，服务重建不漏线程
        private val companionGestureHandler: Handler by lazy {
            Handler(AppExecutors.newHandlerThread("ap-gesture").apply { start() }.looper)
        }
        @Volatile var running = false
        @Volatile var lastPackage = ""
        @Volatile var lastPackageAt = 0L
        @Volatile var eventCount = 0
        @Volatile var instance: ApAccessibilityService? = null
    }
}

/**
 * 通知读取服务：用户在系统设置里开启后，保留最近通知的
 * 应用/标题/内容，供对话里查通知。没开启就不运行。
 */
class ApNotificationListener : NotificationListenerService() {
    override fun onListenerConnected() {
        ServiceGuard.installCrashLog(this)
        running = true
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        ServiceGuard.guardUnit("AccessServices") {
            onNotificationPostedInner(sbn)
        }
    }

    private fun onNotificationPostedInner(
        sbn: StatusBarNotification?) {
        val n = sbn?.notification ?: return
        val extras = n.extras
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)
            ?.toString().orEmpty().take(200)
        val text = extras?.getCharSequence(Notification.EXTRA_TEXT)
            ?.toString().orEmpty().take(1000)
        if (title.isBlank() && text.isBlank()) return
        synchronized(recent) {
            if (recent.firstOrNull() ==
                Triple(sbn.packageName, title, text)) return
            recent.add(0, Triple(sbn.packageName, title, text))
            while (recent.size > 50) recent.removeAt(recent.lastIndex)
        }
    }

    override fun onListenerDisconnected() {
        running = false
    }

    companion object {
        @Volatile var running = false
        val recent = mutableListOf<Triple<String, String, String>>()
        fun snapshot(): List<Triple<String, String, String>> =
            synchronized(recent) { recent.toList() }
    }
}
