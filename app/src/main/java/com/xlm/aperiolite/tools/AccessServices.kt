package com.xlm.aperiolite.tools

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.graphics.Path
import android.graphics.Rect
import android.accessibilityservice.GestureDescription
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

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
        if (pkg.isNotEmpty()) {
            lastPackage = pkg
            eventCount++
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        running = false
        if (instance === this) instance = null
        super.onDestroy()
    }

    /** 读当前屏幕可见文字（去重、限量），没开无障碍返回空。 */
    fun screenText(): List<String> {
        val root = rootInActiveWindow ?: return emptyList()
        val out = linkedSetOf<String>()
        var budget = 2000
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 40 || out.size >= 80 ||
                budget-- <= 0) return
            listOf(n.text, n.contentDescription).forEach { v ->
                val t = v?.toString()?.trim().orEmpty()
                if (t.isNotEmpty()) out += t.take(120)
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(root, 0)
        return out.toList()
    }

    /** 按文字点击：先找可点节点，找不到就点文字所在位置。 */
    fun clickText(target: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val q = target.trim()
        if (q.isEmpty()) return false
        var fallback: Rect? = null
        var budget = 2000
        fun walk(n: AccessibilityNodeInfo?, depth: Int): Boolean {
            if (n == null || depth > 40 || budget-- <= 0) return false
            val label = listOf(n.text, n.contentDescription)
                .joinToString(" ") { it?.toString().orEmpty() }
            if (q in label) {
                var cur: AccessibilityNodeInfo? = n
                while (cur != null) {
                    if (cur.isClickable && cur.isEnabled &&
                        cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                    cur = cur.parent
                }
                val r = Rect(); n.getBoundsInScreen(r)
                if (!r.isEmpty && fallback == null) fallback = r
            }
            for (i in 0 until n.childCount) if (walk(n.getChild(i), depth + 1)) return true
            return false
        }
        if (walk(root, 0)) return true
        val r = fallback ?: return false
        return tap(r.centerX().toFloat(), r.centerY().toFloat())
    }

    fun tap(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        return dispatchGesture(
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 80)).build(),
            null, null)
    }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float): Boolean {
        val path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        return dispatchGesture(
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 260)).build(),
            null, null)
    }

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

    companion object {
        @Volatile var running = false
        @Volatile var lastPackage = ""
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
