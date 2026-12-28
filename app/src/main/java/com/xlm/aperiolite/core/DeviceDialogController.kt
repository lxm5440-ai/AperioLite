package com.xlm.aperiolite.core

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import com.xlm.aperiolite.data.DeviceChatStore
import com.xlm.aperiolite.data.Store
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 平等 AP 节点「设备对话控制」核心控制器（一/二/三期统一收口）。
 *
 * - 一期（远程执行）：自然语言指令解析（打开相机、打开应用、打开 AP、音量/亮度/手电/响铃、
 *   查电量/状态、发最新照片回传）；
 * - 二期（远程查看）：受控截屏（依赖 Shizuku 授权，未授权时明确提示原因，绝不假报成功）；
 * - 三期（远程交互）：受控点击/滑动/输入/按键（依赖独立 per-device「允许对方看屏/操控」开关，
 *   默认关闭，且需 Shizuku 授权）。
 */
object DeviceDialogController {
    private const val PREF_NAME = "device_remote_screen_prefs_v1"
    private const val KEY_ALLOW_PREFIX = "allow_screen_"
    private const val MAX_PHOTO_BYTES = 20L * 1024L * 1024L

    // 保存刚由 screen-capture / latest-photo 产出的本地待回传文件，供 NodeServer 回传给对端
    private val pendingReplyFiles = ConcurrentHashMap<String, File>()

    fun isScreenControlAllowed(ctx: Context, peerId: String): Boolean {
        if (peerId.isBlank()) return false
        return ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ALLOW_PREFIX + peerId, false)
    }

    fun setScreenControlAllowed(ctx: Context, peerId: String, allowed: Boolean) {
        if (peerId.isBlank()) return
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ALLOW_PREFIX + peerId, allowed).apply()
    }

    fun consumePendingReplyFile(requestId: String): File? {
        if (requestId.isBlank()) return null
        return pendingReplyFiles.remove(requestId)
    }

    fun stashPendingReplyFile(requestId: String, file: File) {
        if (requestId.isBlank() || !file.exists()) return
        pendingReplyFiles[requestId] = file
        // 防泄漏：最多保留 16 个待回传条目
        if (pendingReplyFiles.size > 16) {
            val firstKey = pendingReplyFiles.keys.firstOrNull()
            if (firstKey != null && firstKey != requestId) pendingReplyFiles.remove(firstKey)
        }
    }

    /** 本机当前真实可提供的能力清单（绝不虚报未授权能力）。 */
    fun capabilitiesSummary(ctx: Context, peerId: String): String {
        val shizukuOk = runCatching { ShizukuChannel.authorized() }.getOrDefault(false)
        val screenAllowed = isScreenControlAllowed(ctx, peerId)
        return buildString {
            append("远程执行：可用（开应用/调音量/手电/响铃/剪贴板/查电量/传文件）")
            append("；看屏与操控开关：").append(if (screenAllowed) "已允许" else "未开启（默认关闭）")
            append("；Shizuku 截屏/点击通道：").append(if (shizukuOk) "已授权" else "未授权")
        }
    }

    /** 把自然语言短指令映射为 (kind, text) 结构化 AP->AP 命令。 */
    fun parseNaturalCommand(raw: String): Pair<String, String>? {
        val t = raw.trim()
        if (t.isEmpty()) return null
        val lower = t.lowercase()
        return when {
            "最新照片" in t || "发照片" in t || "照片发过来" in t || "相册最新" in t ->
                "latest-photo" to ""
            "截屏" in t || "截图" in t || "看屏幕" in t || "当前屏幕" in t || "查看屏幕" in t ->
                "screen-capture" to ""
            "打开相机" in t || "开相机" in t || "启动相机" in t ->
                "open-camera" to ""
            "打开ap" in lower || "打开aperio" in lower || "打开本应用" in t ->
                "open-ap" to ""
            "能力" in t || "支持什么" in t || "权限状态" in t ->
                "capabilities" to ""
            "电量" in t || "还有多少电" in t ->
                "battery" to ""
            "状态" in t || "在线" in t ->
                "device-info" to ""
            "手电" in t && ("关" in t || "灭" in t) ->
                "flashlight-off" to ""
            "手电" in t ->
                "flashlight-on" to ""
            "停响铃" in t || "别响了" in t || "停止响铃" in t ->
                "ring-stop" to ""
            "响铃" in t || "找手机" in t || "找机" in t ->
                "ring" to ""
            "震动" in t ->
                "vibrate" to "400"
            "唤醒屏幕" in t || "亮屏" in t ->
                "screen-wake" to ""
            "当前音量" in t || "查音量" in t ->
                "volume-get" to ""
            "静音" in t ->
                "volume-mute" to ""
            "取消静音" in t ->
                "volume-unmute" to ""
            "音量" in t -> {
                val pct = Regex("""(\d{1,3})""").find(t)?.groupValues?.getOrNull(1)?.toIntOrNull()
                when {
                    pct != null && pct in 0..100 -> "volume-set" to pct.toString()
                    "大" in t || "加" in t || "高" in t || "+" in t -> "volume-up" to ""
                    "小" in t || "减" in t || "低" in t || "-" in t -> "volume-down" to ""
                    else -> "volume-get" to ""
                }
            }
            "亮度" in t -> {
                val pct = Regex("""(\d{1,3})""").find(t)?.groupValues?.getOrNull(1)?.toIntOrNull()
                if (pct != null && pct in 0..100) "brightness-set" to pct.toString()
                else null
            }
            "返回" == t || "返回键" in t -> "ui-key" to "BACK"
            "回桌面" in t || "桌面" == t || "home" == lower -> "ui-key" to "HOME"
            "点击" in t -> {
                val nums = Regex("""(\d{1,5})\s*[,，\s]\s*(\d{1,5})""").find(t)
                if (nums != null) "ui-click" to "${nums.groupValues[1]} ${nums.groupValues[2]}"
                else null
            }
            "滑动" in t -> {
                val nums = Regex("""(\d{1,5})\s*[,，\s]\s*(\d{1,5})\s*[,，\s]\s*(\d{1,5})\s*[,，\s]\s*(\d{1,5})""").find(t)
                if (nums != null) {
                    "ui-swipe" to "${nums.groupValues[1]} ${nums.groupValues[2]} ${nums.groupValues[3]} ${nums.groupValues[4]}"
                } else null
            }
            t.startsWith("输入 ") || t.startsWith("输入：") || t.startsWith("输入:") -> {
                val txt = t.drop(2).trimStart('：', ':', ' ').trim()
                if (txt.isNotEmpty()) "ui-input" to txt else null
            }
            t.startsWith("打开") && t.length in 3..20 -> {
                val app = t.removePrefix("打开").trim().trimEnd('。', '！', '!')
                if (app.isNotEmpty()) "open-app" to app else null
            }
            t.startsWith("http://", ignoreCase = true) || t.startsWith("https://", ignoreCase = true) ->
                "open-url" to t
            else -> null
        }
    }

    /** 一期：打开系统相机。 */
    fun openCamera(ctx: Context): Pair<Boolean, String> = runCatching {
        val intent = Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(intent)
        true to "已在对方打开相机"
    }.getOrElse {
        false to "对方打开相机失败（可能没有默认相机或被系统限制）"
    }

    /** 一期：把本机 AP 主界面拉到前台。 */
    fun openAp(ctx: Context): Pair<Boolean, String> = runCatching {
        val launch = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)
            ?: return false to "未找到对方 Aperio 启动入口"
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        ctx.startActivity(launch)
        true to "已在对方打开 Aperio"
    }.getOrElse {
        false to "打开对方 Aperio 失败"
    }

    /** 一期：获取最新一张相册照片并拷贝到缓存目录，返回 (ok, message, file?)。 */
    fun captureLatestPhoto(ctx: Context): Triple<Boolean, String, File?> = runCatching {
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.SIZE
        )
        val sort = "${MediaStore.Images.Media.DATE_ADDED} DESC"
        val cursor = ctx.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            projection, null, null, sort
        ) ?: return Triple(false, "读不到对方相册（可能未授照片权限）", null)
        cursor.use { c ->
            if (!c.moveToFirst()) return Triple(false, "对方相册里没有照片", null)
            val id = c.getLong(0)
            val name = (c.getString(1) ?: "photo.jpg").replace(Regex("[\\\\/:*?\"<>|]"), "_")
            val size = c.getLong(2)
            if (size > MAX_PHOTO_BYTES) {
                return Triple(false, "最新照片超过 20MB，未自动回传", null)
            }
            val uri = Uri.withAppendedPath(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id.toString())
            val dst = File(DeviceChatStore.mediaCacheDir(ctx), "remote_${System.currentTimeMillis()}_$name")
            var total = 0L
            ctx.contentResolver.openInputStream(uri)?.use { input ->
                dst.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > MAX_PHOTO_BYTES) {
                            dst.delete()
                            return Triple(false, "最新照片超过 20MB，未自动回传", null)
                        }
                        out.write(buf, 0, n)
                    }
                }
            } ?: return Triple(false, "读取对方照片内容失败（权限不足）", null)
            if (total <= 0L) {
                dst.delete()
                return Triple(false, "读取到的照片为空", null)
            }
            Triple(true, "已获取对方最新照片：$name", dst)
        }
    }.getOrElse {
        Triple(false, "读取对方最新照片失败：请检查照片/存储权限", null)
    }

    /** 二期：受控截屏（依赖 Shizuku 授权）。 */
    fun captureScreen(ctx: Context): Triple<Boolean, String, File?> {
        if (!runCatching { ShizukuChannel.authorized() }.getOrDefault(false)) {
            return Triple(
                false,
                "对方尚未授权 Shizuku，无法远程截屏；请在对端开启 Shizuku 并授权后重试",
                null
            )
        }
        val (ok, bytes) = ShizukuChannel.runShellBytesResult("screencap -p")
        if (!ok || bytes == null || bytes.size < 256) {
            return Triple(false, "对方截屏失败或结果为空", null)
        }
        val dst = File(DeviceChatStore.mediaCacheDir(ctx), "screen_${System.currentTimeMillis()}.png")
        return runCatching {
            dst.writeBytes(bytes)
            Triple(true, "已截取对方屏幕（${DeviceInterconnectBridge.formatSize(bytes.size.toLong())}）", dst)
        }.getOrElse {
            Triple(false, "保存对方截屏失败", null)
        }
    }

    /** 三期：受控远程点击/滑动/输入/按键（依赖 Shizuku 授权与开关）。 */
    fun remoteClick(text: String): Pair<Boolean, String> {
        val parts = text.trim().split(Regex("\\s+"))
        val x = parts.getOrNull(0)?.toIntOrNull()
        val y = parts.getOrNull(1)?.toIntOrNull()
        if (x == null || y == null || x !in 0..10000 || y !in 0..10000) {
            return false to "点击坐标格式不对，需要：x y（0~10000）"
        }
        if (!ShizukuChannel.authorized()) return false to "对方未授权 Shizuku，无法远程点击"
        val (ok, out) = ShizukuChannel.runShell("input tap $x $y")
        return if (ok) true to "已在对方点击 ($x, $y)"
        else false to "远程点击失败：${out.take(120)}"
    }

    fun remoteSwipe(text: String): Pair<Boolean, String> {
        val parts = text.trim().split(Regex("\\s+"))
        if (parts.size < 4) return false to "滑动参数格式不对，需要：x1 y1 x2 y2 [ms]"
        val x1 = parts[0].toIntOrNull()
        val y1 = parts[1].toIntOrNull()
        val x2 = parts[2].toIntOrNull()
        val y2 = parts[3].toIntOrNull()
        val dur = parts.getOrNull(4)?.toIntOrNull()?.coerceIn(80, 2000) ?: 260
        if (listOf(x1, y1, x2, y2).any { it == null || it !in 0..10000 }) {
            return false to "滑动坐标超出范围（0~10000）"
        }
        if (!ShizukuChannel.authorized()) return false to "对方未授权 Shizuku，无法远程滑动"
        val (ok, out) = ShizukuChannel.runShell("input swipe $x1 $y1 $x2 $y2 $dur")
        return if (ok) true to "已在对方滑动 ($x1,$y1)→($x2,$y2)"
        else false to "远程滑动失败：${out.take(120)}"
    }

    fun remoteKey(text: String): Pair<Boolean, String> {
        val code = when (text.trim().uppercase()) {
            "BACK", "4" -> 4
            "HOME", "3" -> 3
            "RECENTS", "APP_SWITCH", "187" -> 187
            "ENTER", "66" -> 66
            else -> return false to "仅支持安全按键：BACK / HOME / RECENTS / ENTER"
        }
        if (!ShizukuChannel.authorized()) return false to "对方未授权 Shizuku，无法发送按键"
        val (ok, out) = ShizukuChannel.runShell("input keyevent $code")
        return if (ok) true to "已在对方触发按键 ${text.trim().uppercase()}"
        else false to "远程按键失败：${out.take(120)}"
    }

    fun remoteInput(text: String): Pair<Boolean, String> {
        val clean = text.trim().take(200)
        if (clean.isEmpty()) return false to "输入内容为空"
        if (!ShizukuChannel.authorized()) return false to "对方未授权 Shizuku，无法远程输入"
        val safe = clean.replace("'", "'\"'\"'").replace(" ", "%s")
        val (ok, out) = ShizukuChannel.runShell("input text '$safe'")
        return if (ok) true to "已在对方输入文本"
        else false to "远程输入失败：${out.take(120)}"
    }
}
