package com.xlm.aperiolite.core

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.xlm.aperiolite.data.Store
import com.xlm.aperiolite.tools.BuiltinPlugins
import com.xlm.aperiolite.tools.Risk
import com.xlm.aperiolite.tools.defaultTools
import com.xlm.aperiolite.tools.ExternalTaint
import com.xlm.aperiolite.tools.confirmedArgAfterUserConfirm
import com.xlm.aperiolite.tools.needsPaymentConfirm
import com.xlm.aperiolite.tools.safe
import com.xlm.aperiolite.tools.ToolPipeline
import com.xlm.aperiolite.tools.stripPaymentMarker
import com.xlm.aperiolite.tools.parseModelCall
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Muse 直接操控 AP：结构化指令通道。
 *
 * Muse 不再只发自然语言等 AP 的模型慢慢想，而是往同一条加密中转队列
 * （见 MuseRelay）发 type="ap-command" 的结构化指令：工具英文名 +
 * 参数 JSON。AP 轮询到就直接走现有工具执行层（toolFromModelCall 解析
 * 参数、PermissionBoundary 统一权限边界裁决、ToolPipeline 真执行），不经过 AP 本机模型，
 * 执行完把回执写回同一条任务再同步回中转，Muse 读回执确认真办成。
 *
 * 规矩与用户定死的一致，不因为是指令通道就放宽：
 * - 除支付/购买外不确认、直接执行；支付类先落盘待确认并真
 *   送达手机（前台弹窗、后台高优先通知点开弹窗），用户点
 *   执行才真办并回推终局回执，取消/超时明说未执行
 *   （指令里自带「已确认付款」标记先剥掉再判闸，防绕过）。
 * - 禁止级（Risk.BLOCK/毁系统）直接拒绝。
 * - 停止真停：每件工具领 Stop 令牌，用户点停止后续件不再执行。
 * - 防重放：指令带过期时间（默认 10 分钟、最长 60 分钟），过期不执行；
 *   执行前先落盘「已收到」，崩溃/重启后不重复执行，结果未知明说。
 * - 一条指令件数不设限制（防失控顶 MAX_COMMANDS 件），
 *   顺序执行逐件回执，默认一件失败就停后面的。
 * 协议细节见 docs/muse-ap-command.md。后台线程调用。
 */
object ApCommand {
    const val TYPE = "ap-command"
    // 状态标签统一认 TaskRecovery（跨设备一处定义，
    // 取值与旧协议逐字相同，旧任务照常认）
    const val STATUS_PENDING = TaskRecovery.PENDING_AP
    const val STATUS_RECEIVED = TaskRecovery.RECEIVED
    const val STATUS_DONE = TaskRecovery.DONE
    const val STATUS_FAILED = TaskRecovery.FAILED
    const val STATUS_NEED_CONFIRM = TaskRecovery.NEED_CONFIRM
    const val STATUS_REFUSED = TaskRecovery.REFUSED
    const val STATUS_EXPIRED = TaskRecovery.EXPIRED

    val TERMINAL = listOf(STATUS_DONE, STATUS_FAILED,
        STATUS_NEED_CONFIRM, STATUS_REFUSED, STATUS_EXPIRED)

    private val running = AtomicBoolean(false)
    private val polling = AtomicBoolean(false)
    private val wakeRequested = AtomicBoolean(false)
    // 唤醒刚到：下一轮防缓存直拉（fresh），其余热档走条件请求
    private val wakeFresh = AtomicBoolean(false)
    private val wakePublishing = AtomicBoolean(false)
    private val wakeStarted = AtomicBoolean(false)
    @Volatile private var foreground = false
    @Volatile private var lastActivityAt = 0L

    /** 界面层前台/后台告知（MainActivity onResume/onPause）：前台热档约 1 秒一轮。 */
    fun setForeground(fg: Boolean) {
        foreground = fg
        if (fg) lastActivityAt = System.currentTimeMillis()
    }

    /**
     * 后台常驻轮询（直通加速第一档）：自适应节奏见
     * RelayPollSchedule 双档自适应——有待执行 1 秒一轮；热档
     * （前台/收到或执行指令后 5 分钟内）约 1 秒一轮；冷档
     * 15→30 秒省电省配额；断线指数退避封顶 60 秒。
     * 条件请求 304 不重复下载整包（MuseRelay 缓存），心跳探活
     * 就是这轮条件请求本身，成功时刻记 museRelayLastProbe；
     * 不单独上传心跳刷提交。没配对只睡不发请求。进程被杀就停，
     * 不自己拉活，下次开 AP/服务恢复。
     */
    fun ensurePolling(ctx: Context) {
        if (!polling.compareAndSet(false, true)) return
        val appCtx = ctx.applicationContext
        // Altare 长轮询主通道（秒级送达）；下面的队列轮询
        // 降为兜底，中转断线时指令仍能进来，同 id 只办一次
        RelayClient.ensureStarted(appCtx)
        ensureWakeSubscriber(appCtx)
        AppExecutors.newDaemonThread("ap-command-poll") {
            val store = Store(appCtx)
            var idleStreak = 0
            var failStreak = 0
            while (true) {
                var pending = false
                var handled = 0
                val paired = runCatching {
                    MuseRelay.hasPairing(store)
                }.getOrDefault(false)
                if (paired) {
                    val result = runCatching {
                        // 防缓存直拉只用在唤醒刚到这一轮：热档每秒
                        // 全量直拉会烧 GitHub 配额（约 3600 次/时）
                        // 且整包下载；条件请求 ETag 变了照样立刻
                        // 拿到新队列，304 不计配额不下载（核查
                        // 2026-12-21 收窄，五段压缩的送达速度不变）
                        val fresh = wakeFresh.getAndSet(false)
                        val (ok, msg) = MuseRelay.sync(store, fresh = fresh)
                        if (!ok) store.museRelayStatus = msg
                        if (ok) {
                            handled = processPending(appCtx, store)
                            if (handled > 0) {
                                // 回执直推免二次拉取，冲突自动回退
                                MuseRelay.pushLocal(store)
                                publishWake(store, RelayWake.KIND_RECEIPT)
                            }
                        }
                        ok
                    }
                    if (result.getOrDefault(false)) {
                        failStreak = 0
                    } else {
                        failStreak++
                    }
                    val inbox = store.loadNodeInbox()
                    for (i in 0 until inbox.length()) {
                        val t = inbox.optJSONObject(i) ?: continue
                        if (t.optString("type") == TYPE &&
                            t.optString("status") == STATUS_PENDING) {
                            pending = true; break
                        }
                    }
                }
                val msSinceActivity =
                    System.currentTimeMillis() - lastActivityAt
                val cold = !foreground &&
                    msSinceActivity >= RelayPollSchedule.HOT_WINDOW_MS
                if (handled > 0 || pending) {
                    lastActivityAt = System.currentTimeMillis()
                    idleStreak = 0
                } else if (!cold) {
                    // 热档/前台期间不累加空闲轮数，否则热档一
                    // 过期 idleStreak 已 ~100，冷档直接跳 30 秒、
                    // 永远不经过 15 秒过渡档
                    idleStreak = 0
                }
                val delayMs = if (!paired) 30_000L
                else RelayPollSchedule.nextDelayMs(
                    foreground, pending,
                    System.currentTimeMillis() - lastActivityAt,
                    idleStreak, failStreak)
                // 冷档第一轮先用 idleStreak=0 的 15 秒，算完
                // 再累加，下一轮才进 30 秒（1→15→30 过渡）
                if (cold && handled == 0 && !pending) idleStreak++
                try {
                    // 分片睡：长连接唤醒一到立刻醒来拉队列，
                    // 不等满轮询间隔；唤醒失败则原节奏轮询兜底
                    var slept = 0L
                    while (slept < delayMs &&
                        !wakeRequested.getAndSet(false)) {
                        val chunk = minOf(200L, delayMs - slept)
                        Thread.sleep(chunk)
                        slept += chunk
                    }
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    polling.set(false)
                    return@newDaemonThread
                }
            }
        }.apply { start() }
    }

    /**
     * 长连接唤醒订阅（第二档）：一条 HTTPS 流式长连接挂在
     * ntfy.sh 不可猜主题上，Muse 发指令后发唤醒信号，这里
     * 收到立刻叫醒轮询线程拉加密队列执行。只收信号不收指令，
     * 密钥不发出。断线指数退避重连，失败期间轮询兜底；
     * 没配对只睡不连。进程被杀就停，不自己拉活、不加前台
     * 服务（耗电/保活取舍：靠现有悬浮球/唤醒服务保进程，
     * 长连接本身空闲只有 keepalive 心跳，耗电远低于高频轮询）。
     */
    private fun ensureWakeSubscriber(ctx: Context) {
        if (!wakeStarted.compareAndSet(false, true)) return
        AppExecutors.newDaemonThread("ap-command-wake") {
            val store = Store(ctx)
            // 复用 SharedHttp 共享池/调度器，不再裸建 OkHttpClient；
            // 派生客户端继承 base 的 pingInterval 30 秒（HTTP/2
            // 探活帧）：OneUI 后台半开连接（NAT 映射悄悄过期、
            // 进程被冻后解冻）靠 ping 不回包早发现，不傻等读超时。
            // readTimeout 保持 90 秒：ntfy keepalive 约 45 秒一行，
            // 90 秒 = 容忍漏一行再断，HTTP/1.1 没 ping 时靠它兜底
            // 判死；再收紧会在后台网络被系统攒批时假断线反复重连。
            val client = SharedHttp.client(
                connectSec = 15, readSec = 90,
                writeSec = 10, callSec = 0)
            var failStreak = 0
            // 重连游标：最后一条 message 的 id，跨重连保留，
            // 断线期间缓存的唤醒靠 ?since= 补发（见 RelayWake）；
            // 换配对 secret = 换主题，旧游标作废重记
            var lastEventId: String? = null
            var cursorSecret = ""
            while (true) {
                val secret = runCatching {
                    if (MuseRelay.hasPairing(store))
                        store.museRelaySecret else ""
                }.getOrDefault("")
                if (secret.length < 12) {
                    Thread.sleep(30_000L)
                    continue
                }
                if (secret != cursorSecret) {
                    cursorSecret = secret
                    lastEventId = null
                }
                try {
                    val req = Request.Builder()
                        .url(RelayWake.subscribeUrl(
                            secret, RelayWake.KIND_COMMAND,
                            lastEventId))
                        .build()
                    client.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            // 游标过期/被拒（4xx 且非 429）或连续非 2xx 重试仍失败时丢掉游标，
                            // 下一轮不带 since 重订，避免卡死在坏游标上，同时避免单次 5xx/429 误丢缓存
                            if (lastEventId != null &&
                                ((resp.code in 400..499 && resp.code != 429) ||
                                    failStreak >= 2)) {
                                lastEventId = null
                            }
                            throw IllegalStateException(
                                "wake http " + resp.code)
                        }
                        val reader = resp.body?.charStream()
                            ?.buffered() ?: return@use
                        while (true) {
                            val line = reader.readLine() ?: break
                            // 收到真数据行（open/keepalive/message）
                            // 才算连通清退避：只回 200 就断的假连接
                            // 若在 200 处清零，会 2 秒一轮无限重连
                            // 刷 ntfy（核查 2026-12-21）
                            failStreak = 0
                            RelayWake.messageId(line)?.let {
                                lastEventId = it
                            }
                            if (RelayWake.isWakeLine(line)) {
                                wakeRequested.set(true)
                                wakeFresh.set(true)
                                lastActivityAt =
                                    System.currentTimeMillis()
                            }
                        }
                    }
                    failStreak++
                } catch (_: Exception) {
                    failStreak++
                }
                Thread.sleep(RelayWake.reconnectDelayMs(failStreak))
            }
        }.apply { start() }
    }

    /**
     * 发唤醒信号（回执已同步，叫 Muse 侧立刻来读）。失败静默，
     * 轮询兜底。异步守护线程发：ntfy/Clash 抖动超时（各 10 秒）
     * 不阻塞 ap-command-poll 轮询线程拖慢下一条指令。
     */
    private fun publishWake(store: Store, kind: String) {
        // 单飞：上一条唤醒还没发完不叠新线程（连发指令时
        // 不攒一排守护线程打 ntfy），漏发的由轮询兜底
        if (!wakePublishing.compareAndSet(false, true)) return
        // 一次性活走共享池；队列满被拒要把单飞标志
        // 放回去，不然以后唤醒永远发不出去（轮询兜底
        // 仍在，但标志卡死是白白丢一条通道）
        val launched = AppExecutors.launch(
            "ap-command-wake-publish") {
            try {
                publishWakeSync(store, kind)
            } finally {
                wakePublishing.set(false)
            }
        }
        if (!launched) wakePublishing.set(false)
    }

    private fun publishWakeSync(store: Store, kind: String) {
        runCatching {
            val secret = store.museRelaySecret
            if (secret.length < 12) return
            // SharedHttp 同参数返回缓存的同一派生客户端，
            // 每请求直接取不攒新连接池（见 SharedHttp.client）
            val client = SharedHttp.client(
                connectSec = 10, readSec = 10,
                writeSec = 10, callSec = 0)
            val req = Request.Builder()
                .url(RelayWake.publishUrl(secret, kind))
                .post("w".toRequestBody())
                .build()
            client.newCall(req).execute().close()
        }.onFailure { AppLog.swallowed("ApCommand", it) }
    }

    /** 直控待确认：扣费类指令送达手机等用户点执行/取消。
     *  落盘存活（进程被杀重开 AP 还能弹），10 分钟过期。 */
    data class PendingConfirm(
        val id: String, val taskId: String, val index: Int,
        val toolNameEn: String, val toolName: String,
        val text: String, val describe: String,
        val createdAt: Long)
    const val EXTRA_CONFIRM_ID = "ap_confirm_id"
    private const val CONFIRM_PREFS = "ap_pending_confirms"
    private const val CONFIRM_TTL_MS = 10 * 60_000L
    /** 界面层注册：新待确认立刻弹窗（后台线程回调，界面切主线程）。 */
    @Volatile var onPendingConfirm: ((PendingConfirm) -> Unit)? = null
    /** 外部 MCP 确认结果回调：(confirmId, ok, message)。 */
    @Volatile var onExternalConfirmResolved: ((String, Boolean, String) -> Unit)? = null

    private fun loadConfirms(ctx: Context): MutableList<PendingConfirm> {
        val raw = ctx.applicationContext
            .getSharedPreferences(CONFIRM_PREFS, Context.MODE_PRIVATE)
            .getString("list", "[]") ?: "[]"
        val arr = runCatching { JSONArray(raw) }
            .getOrDefault(JSONArray())
        val now = System.currentTimeMillis()
        val out = mutableListOf<PendingConfirm>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val c = PendingConfirm(
                o.optString("id"), o.optString("taskId"),
                o.optInt("index"), o.optString("toolNameEn"),
                o.optString("toolName"), o.optString("text"),
                o.optString("describe"), o.optLong("createdAt"))
            if (c.id.isNotEmpty() && now - c.createdAt <= CONFIRM_TTL_MS)
                out += c
        }
        return out
    }

    private fun saveConfirms(ctx: Context,
                             list: List<PendingConfirm>) {
        val arr = JSONArray()
        list.forEach { c ->
            arr.put(JSONObject()
                .put("id", c.id).put("taskId", c.taskId)
                .put("index", c.index)
                .put("toolNameEn", c.toolNameEn)
                .put("toolName", c.toolName).put("text", c.text)
                .put("describe", c.describe)
                .put("createdAt", c.createdAt))
        }
        ctx.applicationContext
            .getSharedPreferences(CONFIRM_PREFS, Context.MODE_PRIVATE)
            .edit().putString("list", arr.toString()).commit()
    }

    /** 当前待确认清单（过期自动清掉，不再弹）。 */
    fun pendingConfirms(ctx: Context): List<PendingConfirm> {
        val list = loadConfirms(ctx)
        saveConfirms(ctx, list)
        return list
    }

    /** 供独立 MCP 服务提交需本机确认的操作；返回确认单 ID。 */
    fun enqueueExternalConfirm(
        ctx: Context,
        taskId: String,
        tool: com.xlm.aperiolite.tools.Tool,
        text: String
    ): String {
        val confirmId = "$taskId#0"
        enqueueConfirm(ctx.applicationContext, taskId, 0, tool, text)
        return confirmId
    }

    /** 需确认指令送达：落盘 + 通知 + 界面回调弹窗。
     *  返回通知是否真发出去（前台弹窗不靠通知权限）。 */
    private fun enqueueConfirm(ctx: Context, taskId: String,
                               index: Int,
                               tool: com.xlm.aperiolite.tools.Tool,
                               text: String): Boolean {
        val c = PendingConfirm(
            id = taskId + "#" + index, taskId = taskId,
            index = index, toolNameEn = tool.nameEn,
            toolName = tool.name, text = text,
            describe = runCatching { tool.describe(text) }
                .getOrDefault(tool.name),
            createdAt = System.currentTimeMillis())
        synchronized(this) {
            val list = loadConfirms(ctx)
                .filter { it.id != c.id }.toMutableList()
            list += c
            saveConfirms(ctx, list)
        }
        val notified = notifyConfirm(ctx, c)
        runCatching { onPendingConfirm?.invoke(c) }.onFailure { AppLog.swallowed("ApCommand", it) }
        return notified
    }

    private fun notifyConfirm(ctx: Context,
                              c: PendingConfirm): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= 33 &&
                ctx.checkSelfPermission(
                    android.Manifest.permission.POST_NOTIFICATIONS) !=
                    android.content.pm.PackageManager.PERMISSION_GRANTED)
                return false
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE)
                as NotificationManager
            if (!nm.areNotificationsEnabled()) return false
            if (Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(NotificationChannel(
                    "ap2_confirm", "直控确认",
                    NotificationManager.IMPORTANCE_HIGH))
                if (nm.getNotificationChannel("ap2_confirm")
                        ?.importance ==
                    NotificationManager.IMPORTANCE_NONE) return false
            }
            val intent = Intent().setClassName(ctx.packageName,
                "com.xlm.aperiolite.ui.MainActivity")
                .putExtra(EXTRA_CONFIRM_ID, c.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP)
            InternalIntent.attach(ctx, intent)
            val pi = PendingIntent.getActivity(ctx,
                c.id.hashCode(), intent,
                PendingIntent.FLAG_UPDATE_CURRENT or
                    PendingIntent.FLAG_IMMUTABLE)
            val b = NotificationCompat.Builder(ctx, "ap2_confirm")
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle("确认执行（可能扣费）· " + c.toolName)
                // 通知只说人话：直达标注不进通知栏
                .setContentText(com.xlm.aperiolite.data
                    .FakeToolCallGuard.stripDirectLabels(
                        c.describe).trim().take(200))
                .setStyle(NotificationCompat.BigTextStyle()
                    .bigText(com.xlm.aperiolite.data
                        .FakeToolCallGuard.stripDirectLabels(
                            c.describe).trim().take(1000)))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setContentIntent(pi)
                .setAutoCancel(true)
            // 后台/锁屏时全屏拉起确认框；前台靠界面弹窗，
            // 不抢正在用的界面
            if (!foreground) b.setFullScreenIntent(pi, true)
            nm.notify(c.id.hashCode(), b.build())
            true
        } catch (_: Exception) { false }
    }

    /**
     * 用户在确认框点了执行/取消：一次性消费待确认，
     * 执行真跑工具、取消明说未执行，都更新原指令回执
     * 并回推中转+队列。找不到/已过期返回 false。
     */
    fun resolvePendingConfirm(ctx: Context, confirmId: String,
                              confirmed: Boolean): Boolean {
        val appCtx = ctx.applicationContext
        val c = synchronized(this) {
            val list = loadConfirms(appCtx)
            val hit = list.firstOrNull { it.id == confirmId }
            if (hit != null) saveConfirms(appCtx,
                list.filter { it.id != confirmId })
            hit
        } ?: return false
        runCatching {
            val nm = appCtx.getSystemService(
                Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(confirmId.hashCode())
        }.onFailure { AppLog.swallowed("ApCommand", it) }
        // 用户已确认的执行不进共享池：池满被拒会丢掉
        // 已确认的任务且没回执；专用守护线程保证真跑
        AppExecutors.newDaemonThread("ap-command-confirm") {
            val store = Store(appCtx)
            val started = System.currentTimeMillis()
            var ran = false
            var ok = false
            var text = "用户已取消确认，未执行"
            // 取消记取消记忆：同类同范围模型重试不再弹
            // 也不执行（付款件不记类，照常每次确认）
            if (!confirmed) ExternalTaint.declineTool(
                c.toolNameEn, c.text)
            if (confirmed) {
                var tools = defaultTools() +
                    PluginRegistry.activeTools()
                if (PluginRegistry.activeTools().isEmpty()) {
                    runCatching {
                        BuiltinPlugins.registerAll(appCtx, 0) }.onFailure { AppLog.swallowed("ApCommand", it) }
                    tools = defaultTools() +
                        PluginRegistry.activeTools()
                }
                val tool = tools.firstOrNull {
                    it.nameEn == c.toolNameEn }
                if (tool == null) {
                    text = "工具「" + c.toolName + "」现在不在清单里，未执行"
                } else if (PermissionBoundary.decide(
                        RequestSource.REMOTE_DEVICE,
                        BoundaryFacts(
                            destroysSystem =
                                tool.safe().risk == Risk.BLOCK,
                            paymentFinalStep =
                                needsPaymentConfirm(tool, c.text),
                            userConfirmed = true))
                        is BoundaryDecision.Refuse) {
                    text = "禁止操作，已拒绝，未执行"
                } else {
                    if (Stop.stopped) Stop.reset()
                    ran = true
                    // 用户已确认：记批准记忆+付款件带标记，
                    // 免工具内复查再拦、点了确认也办不了
                    // （此前直控确认后不带标记）
                    val r = ToolPipeline.runSingle(appCtx, tool,
                        confirmedArgAfterUserConfirm(
                            tool.nameEn, c.text),
                        Stop.token())
                    ok = r.ok; text = r.text
                }
            }
            if (c.taskId.startsWith("mcp_")) {
                runCatching { onExternalConfirmResolved?.invoke(c.id, ok, text) }
                    .onFailure { AppLog.swallowed("ApCommand.mcpConfirm", it) }
            }
            updateConfirmReceipt(store, c, ran, ok, text, started)
            if (ran) store.markCommandExecuted(c.taskId)
            findTask(store, c.taskId)?.let { task ->
                runCatching { RelayClient.pushReceipt(store, task) }.onFailure { AppLog.swallowed("ApCommand", it) }
            }
            runCatching { MuseRelay.pushLocal(store) }.onFailure { AppLog.swallowed("ApCommand", it) }
            publishWake(store, RelayWake.KIND_RECEIPT)
        }.apply { start() }
        return true
    }

    /** 确认结果写回原指令对应那件回执并重算终局状态。 */
    private fun updateConfirmReceipt(store: Store,
                                     c: PendingConfirm,
                                     ran: Boolean, ok: Boolean,
                                     text: String, started: Long) {
        updateTask(store, c.taskId) { task ->
            val receipts = task.optJSONArray("receipts")
                ?: JSONArray()
            val receipt = JSONObject()
                .put("index", c.index).put("tool", c.toolNameEn)
                .put("ran", ran).put("startedAt", started)
                .put("ok", ok).put("text", text.take(4000))
                .put("durationMs",
                    System.currentTimeMillis() - started)
            val merged = JSONArray()
            var replaced = false
            for (i in 0 until receipts.length()) {
                val r = receipts.optJSONObject(i) ?: continue
                if (r.optInt("index", i) == c.index) {
                    merged.put(receipt); replaced = true
                } else merged.put(r)
            }
            if (!replaced) merged.put(receipt)
            var okCount = 0; var ranCount = 0
            var stillConfirm = false
            for (i in 0 until merged.length()) {
                val r = merged.optJSONObject(i) ?: continue
                if (r.optBoolean("ok")) okCount++
                if (r.optBoolean("ran")) ranCount++
                if (!r.optBoolean("ran") &&
                    "确认" in r.optString("text") &&
                    "取消" !in r.optString("text") &&
                    "超时" !in r.optString("text"))
                    stillConfirm = true
            }
            val status = when {
                stillConfirm -> STATUS_NEED_CONFIRM
                okCount == merged.length() -> STATUS_DONE
                else -> STATUS_FAILED
            }
            val summary = buildString {
                append("AP 直控回执：共 ").append(merged.length())
                    .append(" 件，真执行 ").append(ranCount)
                    .append(" 件，成功 ").append(okCount).append(" 件。")
                for (i in 0 until merged.length()) {
                    val r = merged.optJSONObject(i) ?: continue
                    append("\n")
                        .append(if (r.optBoolean("ok")) "✓ " else "✕ ")
                        .append(r.optString("tool")).append("：")
                        .append(r.optString("text").take(500))
                }
            }
            task.put("status", status)
                .put("result", summary.take(8000))
                .put("receipts", merged)
                .put("finishedAt", System.currentTimeMillis())
                .put("executedAt", System.currentTimeMillis())
                .put("receiptStage", ReceiptStage.EXECUTED)
        }
    }

    /**
     * 处理收件箱里全部待执行的 ap-command，返回处理了几条。
     * 调用方（中转轮询）随后 MuseRelay.sync 把回执推回中转。
     * 并发调用只有一个真跑，其余直接返回 0，不重复执行。
     */
    fun processPending(ctx: Context, store: Store): Int {
        if (!running.compareAndSet(false, true)) return 0
        try {
            var processed = 0
            // 先收集 id 再逐条处理：执行中收件箱会被同步合并改写，
            // 按 id 回查最新一条，不拿旧快照覆盖回执
            val ids = mutableListOf<String>()
            val inbox = store.loadNodeInbox()
            for (i in 0 until inbox.length()) {
                val t = inbox.optJSONObject(i) ?: continue
                if (t.optString("type") != TYPE) continue
                if (t.optString("status") in TERMINAL) continue
                ids += t.optString("id")
            }
            for (id in ids) {
                if (id.isEmpty()) continue
                if (processOne(ctx, store, id)) processed++
            }
            return processed
        } finally {
            running.set(false)
        }
    }

    /** 处理一条指令；真处理了（写了回执）返回 true。 */
    private fun processOne(ctx: Context, store: Store, id: String): Boolean {
        val task = findTask(store, id) ?: return false
        val now = System.currentTimeMillis()
        when (ApCommandLogic.classify(task, now)) {
            ApCommandLogic.State.DONE -> return false
            ApCommandLogic.State.EXPIRED -> {
                finish(store, id, STATUS_EXPIRED,
                    "指令已过期，未执行（发出后超过有效期，" +
                        "要办请让 Muse 重新发）", JSONArray())
                return true
            }
            ApCommandLogic.State.STALE_RECEIVED -> {
                // 结果未知 = 可能已真执行，按已执行记账本防重跑；
                // 状态是执行失败不是已执行，不冒充成功
                finish(store, id, STATUS_FAILED,
                    "上次收到指令后中断，结果未知，为防重复执行" +
                        "没有再跑；请先确认手机现状，要办让 Muse 重发",
                    JSONArray(), ranTools = true)
                return true
            }
            ApCommandLogic.State.INVALID -> {
                finish(store, id, STATUS_FAILED,
                    "指令格式不对，未执行：" +
                        ApCommandLogic.invalidReason(task), JSONArray())
                return true
            }
            ApCommandLogic.State.PENDING -> Unit
        }
        // 防重复执行复查：账本里有这条 id = 以前真执行过，
        // 即使队列合并把终局冲掉也不重跑，明说跳过
        if (ExecutedLedger.contains(store.executedCommandIds(), id)) {
            finish(store, id, STATUS_DONE,
                "这条指令以前已执行过（账本复查命中），" +
                    "为防重复执行跳过，未再跑", JSONArray())
            return true
        }
        val commands = ApCommandLogic.commands(task)
        if (commands.isEmpty()) {
            finish(store, id, STATUS_FAILED,
                "指令里没有工具，未执行", JSONArray())
            return true
        }
        // 执行前先落盘「已收到」：中途崩溃/被杀，重启后 classify
        // 会判结果未知、不重复执行，而不是把删文件这类再跑一遍
        updateTask(store, id) {
            it.put("status", STATUS_RECEIVED)
            it.put("receivedAt", now)
            it.put("receiptStage", ReceiptStage.RECEIVED)
        }
        var tools = defaultTools() + PluginRegistry.activeTools()
        if (PluginRegistry.activeTools().isEmpty()) {
            // 轮询可能抢在插件注册前：补注册一次再取，不报假「没这工具」
            runCatching { BuiltinPlugins.registerAll(ctx, 0) }.onFailure { AppLog.swallowed("ApCommand", it) }
            tools = defaultTools() + PluginRegistry.activeTools()
        }
        val stopOnError = task.optBoolean("stopOnError", true)
        val receipts = JSONArray()
        var okCount = 0
        var gateStatus: String? = null
        // 上一轮聊天点过停止的残留标记不能误拦新指令（工作流同理
        // 开跑先 reset）；没停过就不动代次，不打断正在跑的聊天任务。
        // 执行中用户点停止仍立刻生效：代次推进，后续件全拦。
        if (Stop.stopped) Stop.reset()
        val token = Stop.token()
        for ((index, cmd) in commands.withIndex()) {
            val started = System.currentTimeMillis()
            val receipt = JSONObject()
                .put("index", index)
                .put("tool", cmd.tool)
                // ran = 真调了工具执行层；停止/不认识/拒绝/需确认
                // 都保持 false，终局靠它决定进不进已执行账本
                .put("ran", false)
                .put("startedAt", started)
            if (Stop.isStopped(token)) {
                receipt.put("ok", false)
                    .put("text", "用户已停止，未执行")
                    .put("durationMs", 0)
                receipts.put(receipt)
                if (stopOnError) break else continue
            }
            // 参数归一/补齐同执行层；硬问题回执带精准
            // 纠错提示，调用方改参重试一次，不笼统报没给清
            val parsedCall = parseModelCall(tools, cmd.tool,
                cmd.argsJson)
            // 禁止级在解析层先定性：空参/坏参也不能报成
            // 参数问题邀请改参重试，直接拒绝并回 refused
            if (parsedCall.blockedTool != null) {
                receipt.put("ok", false)
                    .put("text", "禁止操作，已拒绝，未执行")
                    .put("durationMs",
                        System.currentTimeMillis() - started)
                receipts.put(receipt)
                if (commands.size == 1) gateStatus = STATUS_REFUSED
                if (stopOnError) break else continue
            }
            val parsedTool = parsedCall.tool
            if (parsedTool == null ||
                parsedCall.text.isBlank()) {
                receipt.put("ok", false)
                    .put("text", if (parsedCall.argFailed)
                        "参数有问题，未执行：" +
                            parsedCall.retryHint
                    else "不认识的工具或参数没给清，未执行：" +
                        cmd.tool)
                    .put("durationMs",
                        System.currentTimeMillis() - started)
                receipts.put(receipt)
                if (stopOnError) break else continue
            }
            val tool = parsedTool
            val rawText = parsedCall.text
            // 付款确认标记只能由用户确认注入，指令自带的一律剥掉再判闸
            val text = stripPaymentMarker(rawText)
            // 统一权限边界裁决（远程来源）：毁系统拒绝、
            // 付款确认送回本机，其余直达，与旧闸门等价
            when (PermissionBoundary.decide(
                    RequestSource.REMOTE_DEVICE,
                    BoundaryFacts(
                        destroysSystem = tool.safe().risk == Risk.BLOCK,
                        paymentFinalStep =
                            needsPaymentConfirm(tool, text)))) {
                is BoundaryDecision.Refuse -> {
                    receipt.put("ok", false)
                        .put("text", "禁止操作，已拒绝，未执行")
                        .put("durationMs",
                            System.currentTimeMillis() - started)
                    receipts.put(receipt)
                    if (commands.size == 1) gateStatus = STATUS_REFUSED
                    if (stopOnError) break else continue
                }
                is BoundaryDecision.Confirm -> {
                    // 真送达确认：落盘待确认+通知+前台弹窗，
                    // 用户点执行后 resolvePendingConfirm 真办
                    // 并回推终局回执，不再只写一句需确认
                    val notified = enqueueConfirm(
                        ctx, id, index, tool, text)
                    receipt.put("ok", false)
                        .put("text", "支付/购买类需用户确认，已在" +
                            "手机弹出确认框" +
                            (if (notified) "并发出通知" else
                                "（通知没发出去，打开 AP 能看到" +
                                    "确认框）") +
                            "，未执行；用户点执行后真办并" +
                            "回推回执，取消/10分钟超时未执行")
                        .put("durationMs",
                            System.currentTimeMillis() - started)
                    receipts.put(receipt)
                    if (commands.size == 1) {
                        gateStatus = STATUS_NEED_CONFIRM
                    }
                    if (stopOnError) break else continue
                }
                BoundaryDecision.Allow -> Unit
            }
            // 调下去就可能有副作用，哪怕随后失败/抛错也算真执行过
            receipt.put("ran", true)
            val result = ToolPipeline.runSingle(ctx, tool, text, token)
            if (result.ok) okCount++
            receipt.put("ok", result.ok)
                .put("text", (result.text + if (parsedCall
                        .notes.isEmpty()) "" else "\n（" +
                    parsedCall.notes.joinToString("；") + "）")
                    .take(4000))
                .put("durationMs", System.currentTimeMillis() - started)
            receipts.put(receipt)
            // 每件落盘一次：进度和已办件数在队列里看得见，
            // 中途被杀也知道办到第几件
            updateTask(store, id) {
                it.put("receipts", JSONArray(receipts.toString()))
            }
            if (!result.ok && stopOnError) break
        }
        val total = commands.size
        val handled = receipts.length()
        val ranCount = ApCommandLogic.ranCount(receipts)
        val allOk = okCount == total
        val status = gateStatus
            ?: if (allOk) STATUS_DONE else STATUS_FAILED
        val summary = buildString {
            append("AP 直控回执：共 ").append(total)
                .append(" 件，处理 ").append(handled)
                .append(" 件，真执行 ").append(ranCount)
                .append(" 件，成功 ").append(okCount).append(" 件")
            if (handled < total) {
                append("，其余 ").append(total - handled)
                    .append(" 件未处理")
            }
            append("。")
            // 件数多时每件摘要缩短，保全部件都进 8000 字
            // 摘要不被尾部截断吞掉；逐件全文在 receipts
            val perReceipt = (7000 / maxOf(total, 1))
                .coerceIn(40, 500)
            for (i in 0 until receipts.length()) {
                val r = receipts.optJSONObject(i) ?: continue
                append("\n")
                    .append(if (r.optBoolean("ok")) "✓ " else "✕ ")
                    .append(r.optString("tool")).append("：")
                    .append(r.optString("text").take(perReceipt))
            }
        }
        // 只有真调过工具才进已执行账本：全被拒绝/需确认/停止/
        // 不认识的指令不进账本，同 id 重发（用户确认后）还能办，
        // 不会被账本复查误判成「以前已执行过」的假成功
        finish(store, id, status, summary, receipts,
            ranTools = ranCount > 0)
        return true
    }

    private fun findTask(store: Store, id: String): JSONObject? {
        val inbox = store.loadNodeInbox()
        for (i in 0 until inbox.length()) {
            val t = inbox.optJSONObject(i) ?: continue
            if (t.optString("id") == id) return t
        }
        return null
    }

    /** 按 id 改最新一条并落盘；同步合并刚改过队列也不覆盖别人。 */
    private fun updateTask(store: Store, id: String,
                           edit: (JSONObject) -> Unit) {
        MuseRelay.locked {
            val inbox = store.loadNodeInbox()
            for (i in 0 until inbox.length()) {
                val t = inbox.optJSONObject(i) ?: continue
                if (t.optString("id") == id) {
                    edit(t)
                    store.saveNodeInbox(inbox)
                    return@locked
                }
            }
        }
    }

    /**
     * 写终局回执并走完三态：已执行落盘后回读复查，状态与回执
     * 条数对得上才标已验证；对不上停在已执行并写明，不假装。
     * 真执行过的（已执行/执行失败）记入账本防重跑；过期/拒绝/
     * 需确认没真执行，不进账本（重发同 id 仍可办）。
     */
    private fun finish(store: Store, id: String, status: String,
                       result: String, receipts: JSONArray,
                       ranTools: Boolean = false) {
        updateTask(store, id) {
            it.put("status", status)
            it.put("result", if (result.length > 8000)
                result.take(7900) + "\n…（摘要太长已截断，共 " +
                    result.length + " 字，逐件全文看 receipts）"
                else result)
            it.put("receipts", receipts)
            it.put("finishedAt", System.currentTimeMillis())
            it.put("executedAt", System.currentTimeMillis())
            it.put("receiptStage", ReceiptStage.EXECUTED)
        }
        if (ranTools) store.markCommandExecuted(id)
        val back = findTask(store, id)
        val verified = back != null && ReceiptStage.verify(
            status, receipts.length(), back.optString("status"),
            back.optJSONArray("receipts")?.length() ?: -1)
        updateTask(store, id) {
            if (verified) {
                it.put("receiptStage", ReceiptStage.VERIFIED)
                it.put("verifiedAt", System.currentTimeMillis())
            } else {
                it.put("verifyNote",
                    "回读复查没对上，回执停在已执行未验证")
            }
        }
    }
}

/**
 * 指令校验纯逻辑（可单测）：状态判定、命令抽取、格式原因。
 * 不碰 Android/工具执行，只看任务 JSON 本身。
 */
object ApCommandLogic {
    /**
     * 防失控顶（不是件数限制）：正常批量远够不到；每件
     * 真执行+逐件落盘回执，200 件已是极长任务。超了整条
     * 未执行明说，不偷偷只跑前半截。有效期（默认 10 分钟
     * 封顶 60）只管开跑前过期，开跑后逐件跑完/用户停止。
     */
    const val MAX_COMMANDS = 200
    const val MAX_ARGS_CHARS = 65536
    const val DEFAULT_TTL_MS = 10 * 60_000L
    const val MAX_TTL_MS = 60 * 60_000L
    /** 已收到却迟迟没回执：超过这个时长判结果未知，不重复执行。 */
    const val STALE_RECEIVED_MS = 10 * 60_000L
    private const val CLOCK_SKEW_MS = 5 * 60_000L
    private val TOOL_NAME_RE = Regex("[a-zA-Z0-9_-]{1,64}")

    enum class State { PENDING, DONE, EXPIRED, STALE_RECEIVED, INVALID }

    data class Command(val tool: String, val argsJson: String)

    fun classify(task: JSONObject, now: Long): State {
        if (task.optString("type") != ApCommand.TYPE) return State.INVALID
        if (task.optString("status") in ApCommand.TERMINAL) {
            return State.DONE
        }
        if (invalidReason(task).isNotEmpty()) return State.INVALID
        val at = task.optLong("at")
        if (at > now + CLOCK_SKEW_MS) return State.INVALID
        // 恢复裁决统一认 TaskRecovery：已收到超时判
        // 结果未知永不重跑、刚收到先不动防并发重跑、
        // 过期不执行、待执行续跑（终局口径用直控
        // 自己的 TERMINAL，与旧判定逐项等价）
        return when (TaskRecovery.recoveryOf(
                task.optString("status"), now,
                expiresAt(task), task.optLong("receivedAt"),
                STALE_RECEIVED_MS, ApCommand.TERMINAL)) {
            TaskRecovery.Recovery.UNKNOWN_NO_RERUN ->
                State.STALE_RECEIVED
            TaskRecovery.Recovery.EXPIRE -> State.EXPIRED
            TaskRecovery.Recovery.RESUME -> State.PENDING
            TaskRecovery.Recovery.LEAVE -> State.DONE
        }
    }

    /** 过期时刻：指令给了 expiresAt 用它（封顶发出后 60 分钟），没给默认 10 分钟。 */
    fun expiresAt(task: JSONObject): Long {
        val at = task.optLong("at")
        val given = task.optLong("expiresAt")
        val cap = at + MAX_TTL_MS
        return when {
            given <= 0 -> at + DEFAULT_TTL_MS
            given > cap -> cap
            else -> given
        }
    }

    /** 格式问题原因；空 = 格式没问题。 */
    fun invalidReason(task: JSONObject): String {
        if (task.optString("id").isEmpty()) return "缺指令编号 id"
        if (task.optLong("at") <= 0) return "缺发出时间 at"
        val v = task.optInt("v", 1)
        if (v != 1) return "指令版本 v=$v 本机不认识"
        val cmds = commands(task)
        if (cmds.isEmpty()) return "缺 tool/commands"
        if (cmds.size > MAX_COMMANDS) {
            return "一件指令 ${cmds.size} 件超过防失控顶 " +
                "$MAX_COMMANDS 件，未执行；拆成几条接着发即可"
        }
        for (c in cmds) {
            if (!TOOL_NAME_RE.matches(c.tool)) {
                return "工具名不对：" + c.tool.take(40)
            }
            if (c.argsJson.length > MAX_ARGS_CHARS) {
                return "工具 " + c.tool + " 参数太长"
            }
        }
        return ""
    }

    /**
     * 抽命令：单件 {tool, args} 或批量 {commands:[{tool,args},…]}。
     * args 给对象转 JSON 字符串，给字符串原样，缺省空对象；
     * 也认 text 字段（直达文本）包成 {text:…}。
     */
    fun commands(task: JSONObject): List<Command> {
        val arr = task.optJSONArray("commands")
        if (arr != null && arr.length() > 0) {
            val out = mutableListOf<Command>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                oneCommand(o)?.let { out += it }
            }
            return out
        }
        return listOfNotNull(oneCommand(task))
    }

    /**
     * 回执里真调过工具执行层的件数（ran=true）。终局进不进
     * 已执行账本看它：拒绝/需确认/停止/不认识的回执 ran=false，
     * 一件都没真跑就不进账本，同 id 重发仍可办。旧回执没 ran
     * 字段按没跑算。
     */
    fun ranCount(receipts: JSONArray): Int {
        var n = 0
        for (i in 0 until receipts.length()) {
            if (receipts.optJSONObject(i)?.optBoolean("ran") == true) n++
        }
        return n
    }

    private fun oneCommand(o: JSONObject): Command? {
        val tool = o.optString("tool").trim()
        if (tool.isEmpty()) return null
        // args 为协议字段，params 为兼容别名（手写批量常用）；
        // 单件与批量同一认法。args/params 给了 null 当没给，
        // 继续回退 params/text，不把 null 当空参吞掉真参数
        fun argOf(key: String): Any? =
            o.opt(key).takeUnless { it == null || it == JSONObject.NULL }
        val argsJson = when (val a = argOf("args") ?: argOf("params")) {
            is JSONObject, is JSONArray -> a.toString()
            is String -> a.ifBlank { "{}" }
            null -> {
                val text = o.optString("text")
                if (text.isNotEmpty()) {
                    JSONObject().put("text", text).toString()
                } else {
                    "{}"
                }
            }
            else -> "{}"
        }
        return Command(tool, argsJson)
    }
}
