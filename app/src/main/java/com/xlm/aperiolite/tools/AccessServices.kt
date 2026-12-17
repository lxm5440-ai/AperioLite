package com.xlm.aperiolite.tools

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.graphics.Path
import android.graphics.Rect
import android.accessibilityservice.GestureDescription
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 无障碍服务：用户在系统设置里开启后，记录当前前台应用，
 * 供办事通道读屏/代点时判断界面。没开启就不运行，不假装可用。
 */
class ApAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() {
        running = true
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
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
        super.onDestroy()
    }

    /**
     * 读当前屏幕可见文字（去重、限量），没开无障碍返回空。
     * 只收用户真看得见的节点文字；截断（条数/单条长度/遍历预算）
     * 必须在结果里明说，不拿前 80 条冒充整屏。
     */
    fun screenText(): List<String> {
        val root = rootInActiveWindow ?: return emptyList()
        val out = linkedSetOf<String>()
        var budget = 2000
        var truncated = false
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 40) return
            if (budget-- <= 0) { truncated = true; return }
            if (n.isVisibleToUser) {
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
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(root, 0)
        val lines = out.toList()
        return if (truncated && lines.isNotEmpty())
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
        val root = rootInActiveWindow ?: return "无障碍读不到当前窗口，未点击"
        val q = target.trim()
        if (q.isEmpty()) return "没说清点什么，未点击"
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
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(root, 0)
        if (hits.isEmpty()) return "当前屏幕没找到看得见的「$q」，未点击"
        val best = hits.filter { it.first }.ifEmpty { hits }
        // 同一位置的父子节点算一个目标；不同位置多个就不猜
        val targets = best.distinctBy {
            it.third.centerX() / 8 to it.third.centerY() / 8 }
        if (targets.size > 1)
            return "当前屏幕有 ${targets.size} 处都像「$q」，分不清点哪个，未点击，说得更具体些"
        val (_, clickable, bounds) = targets[0]
        val before = screenFingerprint()
        val dispatched = clickable?.performAction(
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
        (rootInActiveWindow?.windowId?.toString().orEmpty()) + "|" +
            lastPackage + "|" + screenText().joinToString("\n")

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
        val root = rootInActiveWindow ?: return emptyList()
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
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(root, 0)
        return hits.sortedWith(compareBy({ it.first }, { it.second }))
            .map { it.third }.distinct()
    }

    /** 长按坐标（手势等完成回调，不只派发）。 */
    fun longPress(x: Float, y: Float): Boolean =
        dispatchAndWait(Path().apply { moveTo(x, y) }, 650)

    /** 找带这段文字的可见节点范围；多个命中取文字最短的那个。 */
    fun findBounds(target: String): Rect? {
        val root = rootInActiveWindow ?: return null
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
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(root, 0)
        return best?.second
    }

    /**
     * 往当前聚焦的输入框写文字并回读核对。
     * 没聚焦输入框/写不进/回读对不上都返回 false，不假装输入成功。
     */
    fun setFocusedText(value: String): Boolean {
        val root = rootInActiveWindow ?: return false
        var target: AccessibilityNodeInfo? = null
        var budget = 2500
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 40 || budget-- <= 0 ||
                target != null) return
            if (n.isEditable && n.isFocused) { target = n; return }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(root, 0)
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
                for (i in 0 until n.childCount)
                    walk2(n.getChild(i), depth + 1)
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
        val root = rootInActiveWindow ?: return emptyList()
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
                        r.left, r.top, r.right, r.bottom)
                }
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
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
                "（界面变了），未点击。重新说「编号看屏」"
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
            Handler(HandlerThread("ap-gesture").apply { start() }.looper)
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
        running = true
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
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
