package com.xlm.aperiolite.ui

import android.accessibilityservice.AccessibilityService
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.xlm.aperiolite.core.ChannelPolicy
import com.xlm.aperiolite.data.Store
import com.xlm.aperiolite.data.chatCompletionsUrl
import com.xlm.aperiolite.tools.ApAccessibilityService
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

/**
 * 圈选翻译：长按底部横条（把 Aperio 设为默认助手后）或悬浮球小窗触发。
 * 通道择优截当前屏（根 → Shizuku → 无障碍，不强制无障碍）→ 手指圈选 →
 * 本机 OCR 识别文字（图片不上传）→ 只把文字发给已配好的智谱免费模型
 * glm-4-flash 在线翻译（不走谷歌）→ 底部中文卡片显示原文+译文。
 * 没通道/没悬浮窗、没配智谱密钥都明说。
 */
class CircleTranslateService : Service() {
    companion object {
        @Volatile var running = false
        fun start(ctx: Context): Pair<Boolean, String> {
            if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(ctx))
                return false to "悬浮窗没开，圈选层浮不出来：先去设置→权限开启悬浮窗"
            val hasChannel = ChannelPolicy.bestShellChannel() != null ||
                ApAccessibilityService.instance != null
            if (!hasChannel && !ChannelPolicy.rootEnvironmentPresent(ctx))
                return false to "圈选翻译需要一条已授权通道截屏：根、Shizuku、" +
                    "无障碍任一去设置→权限开启一条，不用全开"
            if (Build.VERSION.SDK_INT < 30 &&
                ChannelPolicy.bestShellChannel() == null &&
                !ChannelPolicy.rootEnvironmentPresent(ctx))
                return false to "这台系统太旧且根/Shizuku 没授权，截不了屏"
            return runCatching {
                ctx.startService(Intent(ctx, CircleTranslateService::class.java))
                true to "圈住要翻译的文字"
            }.getOrElse { false to "圈选翻译启动失败，未打开" }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private var root: FrameLayout? = null
    private var shot: Bitmap? = null
    private var hint: TextView? = null
    private var card: LinearLayout? = null
    private var cardBody: TextView? = null
    private var lastOriginal = ""
    private var lastTranslated = ""
    private var busy = false

    private val density get() = resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density).toInt()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (running) return START_STICKY
        running = true
        wm = getSystemService(WindowManager::class.java)
        // 稍等触发界面（悬浮小窗/助手层）退下再截，免得把自己截进去
        main.postDelayed({ capture() }, 380)
        return START_STICKY
    }

    private fun capture() {
        // 通道择优：根 → Shizuku 先截（后台线程），都没有/失败才无障碍截
        Thread {
            if (ChannelPolicy.bestShellChannel() == null &&
                ApAccessibilityService.instance == null)
                ChannelPolicy.tryRestoreRoot(this)
            val bytes = ChannelPolicy.captureScreenPng()?.second
            val bmp = bytes?.let {
                runCatching { BitmapFactory.decodeByteArray(it, 0, it.size) }
                    .getOrNull()
            }
            main.post {
                if (bmp != null) {
                    shot = bmp; showCircleLayer(bmp)
                } else captureByAccessibility()
            }
        }.start()
    }

    private fun captureByAccessibility() {
        val svc = ApAccessibilityService.instance ?: run {
            toast("没有已授权通道：根/Shizuku/无障碍任一去设置→权限开启")
            stopSelf(); return
        }
        if (Build.VERSION.SDK_INT < 30) {
            toast("这台系统太旧且根/Shizuku 没授权，截不了屏"); stopSelf(); return
        }
        svc.takeScreenshot(0, mainExecutor,
            object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(
                    result: AccessibilityService.ScreenshotResult) {
                    val bmp = runCatching {
                        Bitmap.wrapHardwareBuffer(
                            result.hardwareBuffer, result.colorSpace)
                            ?.copy(Bitmap.Config.ARGB_8888, false)
                    }.getOrNull()
                    runCatching { result.hardwareBuffer.close() }
                    if (bmp == null) {
                        toast("截图失败，再试一次"); stopSelf(); return
                    }
                    shot = bmp
                    showCircleLayer(bmp)
                }
                override fun onFailure(errorCode: Int) {
                    toast("截图失败（系统拒绝），再试一次"); stopSelf()
                }
            })
    }

    private fun showCircleLayer(bmp: Bitmap) {
        val frame = FrameLayout(this)
        val img = ImageView(this).apply {
            setImageBitmap(bmp)
            scaleType = ImageView.ScaleType.FIT_XY
        }
        frame.addView(img, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT))
        // 压暗一层，圈选轨迹看得清
        frame.addView(View(this).apply {
            setBackgroundColor(Color.argb(70, 10, 25, 45))
        }, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT))
        val draw = CircleDrawView(this) { rect -> onCircled(rect) }
        frame.addView(draw, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT))

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(10), dp(10))
            background = glassBg()
        }
        val h = TextView(this).apply {
            text = "圈住要翻译的文字"
            setTextColor(Color.rgb(36, 52, 71)); textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
        }
        hint = h
        top.addView(h, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(chip("取消") { stopSelf() })
        frame.addView(top, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.TOP
            leftMargin = dp(14); rightMargin = dp(14); topMargin = dp(42)
        })

        val bottom = buildCard()
        card = bottom
        frame.addView(bottom, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.BOTTOM
            leftMargin = dp(12); rightMargin = dp(12); bottomMargin = dp(26)
        })

        root = frame
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT)
        runCatching { wm?.addView(frame, params) }
            .onFailure { toast("圈选层打不开，检查悬浮窗权限"); stopSelf() }
    }

    private fun glassBg() = GradientDrawable(
        GradientDrawable.Orientation.TL_BR,
        intArrayOf(Color.argb(238, 244, 250, 255),
            Color.argb(228, 214, 235, 255),
            Color.argb(232, 255, 227, 236))).apply {
        cornerRadius = dp(22).toFloat()
        setStroke(max(1, dp(1)), Color.argb(200, 255, 255, 255))
    }

    private fun chip(text: String, onClick: () -> Unit) = TextView(this).apply {
        this.text = text
        gravity = Gravity.CENTER
        setTextColor(Color.rgb(47, 120, 190)); textSize = 13f
        typeface = Typeface.DEFAULT_BOLD
        setPadding(dp(12), dp(7), dp(12), dp(7))
        background = GradientDrawable().apply {
            cornerRadius = dp(16).toFloat()
            setColor(Color.argb(190, 255, 255, 255))
            setStroke(max(1, dp(1)), Color.argb(150, 145, 199, 242))
        }
        setOnClickListener { onClick() }
    }

    /** 底部中文卡片：原文+译文，可复制、再圈、关闭。 */
    private fun buildCard(): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = glassBg()
            visibility = View.GONE
        }
        val body = TextView(this).apply {
            setTextColor(Color.rgb(36, 52, 71)); textSize = 15f
            setLineSpacing(0f, 1.25f)
            setTextIsSelectable(true)
        }
        cardBody = body
        box.addView(ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(body)
        }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            min(dp(300), resources.displayMetrics.heightPixels / 3)))
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        row.addView(chip("复制译文") {
            if (lastTranslated.isEmpty()) return@chip
            val cm = getSystemService(ClipboardManager::class.java)
            cm?.setPrimaryClip(ClipData.newPlainText("译文", lastTranslated))
            toast("译文已复制")
        })
        row.addView(chip("再圈一次") {
            card?.visibility = View.GONE
            hint?.text = "圈住要翻译的文字"
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(8) }
        })
        row.addView(chip("关闭") { stopSelf() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(8) }
        })
        box.addView(row)
        return box
    }

    private fun showCard(text: String) {
        cardBody?.text = text
        card?.visibility = View.VISIBLE
    }

    private fun onCircled(viewRect: RectF) {
        if (busy) return
        val bmp = shot ?: return
        val dm = resources.displayMetrics
        // 圈选层是全屏，坐标按比例映射回截图
        val sx = bmp.width.toFloat() / dm.widthPixels
        val sy = bmp.height.toFloat() / dm.heightPixels
        var left = (viewRect.left * sx).toInt()
        var top = (viewRect.top * sy).toInt()
        var right = (viewRect.right * sx).toInt()
        var bottom = (viewRect.bottom * sy).toInt()
        // 圈太小/只是点了一下：以落点为中心扩一框
        if (right - left < dp(40) || bottom - top < dp(24)) {
            val cx = (left + right) / 2; val cy = (top + bottom) / 2
            left = cx - dp(130); right = cx + dp(130)
            top = cy - dp(60); bottom = cy + dp(60)
        }
        left = left.coerceIn(0, bmp.width - 1)
        top = top.coerceIn(0, bmp.height - 1)
        right = right.coerceIn(left + 1, bmp.width)
        bottom = bottom.coerceIn(top + 1, bmp.height)
        val crop = runCatching {
            Bitmap.createBitmap(bmp, left, top, right - left, bottom - top)
        }.getOrNull() ?: run { showCard("圈选区域不对，再圈一次"); return }
        busy = true
        hint?.text = "正在识别…"
        showCard("正在本机识别文字…")
        val recognizer = TextRecognition.getClient(
            ChineseTextRecognizerOptions.Builder().build())
        recognizer.process(InputImage.fromBitmap(crop, 0))
            .addOnSuccessListener { result ->
                val lines = result.textBlocks.flatMap { it.lines }
                    .sortedWith(compareBy({ it.boundingBox?.top ?: 0 },
                        { it.boundingBox?.left ?: 0 }))
                    .map { it.text.trim() }.filter { it.isNotEmpty() }
                var text = lines.joinToString("\n").trim()
                if (text.isEmpty()) {
                    // 图片里没字时，用无障碍读圈内界面文字兜底（同样只在本机）
                    text = ApAccessibilityService.instance
                        ?.textInBounds(Rect(left, top, right, bottom))
                        .orEmpty().joinToString("\n").trim()
                }
                recognizer.close()
                if (text.isEmpty()) {
                    busy = false
                    hint?.text = "圈住要翻译的文字"
                    showCard("没识别到文字。圈大一点，或圈文字本身再试。")
                } else translate(text)
            }
            .addOnFailureListener {
                recognizer.close()
                busy = false
                hint?.text = "圈住要翻译的文字"
                showCard("本机识别失败，再圈一次试试。")
            }
    }

    /** 只把识别出的文字发给已配智谱免费模型 glm-4-flash，不上传图片、不走谷歌。 */
    private fun translate(original: String) {
        lastOriginal = original
        lastTranslated = ""
        hint?.text = "正在翻译…"
        showCard("原文：\n" + original + "\n\n翻译中…")
        Thread {
            val result = runCatching { translateSync(original) }
                .getOrElse { e -> "翻译失败：" + (e.message ?: "网络不通") }
            main.post {
                busy = false
                if (!running) return@post
                hint?.text = "圈选翻译"
                if (result.startsWith("翻译失败") ||
                    result.startsWith("还没配")) {
                    showCard("原文：\n" + original + "\n\n" + result)
                } else {
                    lastTranslated = result
                    showCard("原文：\n" + original + "\n\n译文：\n" + result)
                }
            }
        }.start()
    }

    private fun translateSync(original: String): String {
        val store = Store(this)
        // 优先用已配好的智谱配置（哪怕当前选的是别的模型），密钥不外泄
        val zhipu = store.profiles().firstOrNull {
            "bigmodel.cn" in it.baseUrl &&
                store.profileApiKey(it.id).isNotBlank()
        }
        val base: String
        val key: String
        if (zhipu != null) {
            base = zhipu.baseUrl; key = store.profileApiKey(zhipu.id)
        } else if ("bigmodel.cn" in store.baseUrl && store.apiKey.isNotBlank()) {
            base = store.baseUrl; key = store.apiKey
        } else {
            return "还没配智谱密钥：打开 Aperio→模型配置，填智谱免费密钥后再圈选翻译"
        }
        val body = JSONObject()
            .put("model", "glm-4-flash")
            .put("stream", false)
            .put("temperature", 0.2)
            .put("max_tokens", 1024)
            .put("messages", JSONArray()
                .put(JSONObject().put("role", "system").put("content",
                    "你是翻译。把用户给的文字译成简体中文，只输出译文，不要解释、不要加引号。原文已是中文就原样输出。"))
                .put(JSONObject().put("role", "user")
                    .put("content", original.take(4000))))
        val client = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS).build()
        val req = Request.Builder()
            .url(chatCompletionsUrl(base))
            .header("Authorization", "Bearer " + key.trim())
            .post(body.toString()
                .toRequestBody("application/json".toMediaType()))
            .build()
        client.newCall(req).execute().use { r ->
            val raw = r.body?.string().orEmpty()
            if (!r.isSuccessful) {
                return "翻译失败（" + r.code + "）：" + when (r.code) {
                    401, 403 -> "智谱密钥不对或没权限，去模型配置检查"
                    429 -> "免费额度太频繁，稍后再试"
                    404 -> "智谱地址不对，去模型配置检查"
                    else -> "智谱服务暂时出问题，稍后再试"
                }
            }
            val content = runCatching {
                JSONObject(raw).getJSONArray("choices").getJSONObject(0)
                    .getJSONObject("message").opt("content") as? String
            }.getOrNull()?.trim().orEmpty()
            return content.ifEmpty { "翻译失败：模型没返回译文，再圈一次" }
        }
    }

    private fun toast(text: String) {
        main.post { Toast.makeText(this, text, Toast.LENGTH_SHORT).show() }
    }

    override fun onDestroy() {
        running = false
        busy = false
        main.removeCallbacksAndMessages(null)
        root?.let { runCatching { wm?.removeView(it) } }
        root = null; card = null; cardBody = null; hint = null
        shot?.recycle(); shot = null
        super.onDestroy()
    }
}

/** 手指圈选层：画轨迹，松手把轨迹外框交出去。 */
private class CircleDrawView(
    ctx: Context, private val onCircled: (RectF) -> Unit
) : View(ctx) {
    private val path = Path()
    private val bounds = RectF()
    private var drawing = false
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 7f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Color.rgb(64, 170, 255)
    }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 16f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Color.argb(90, 255, 255, 255)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                drawing = true
                path.reset(); path.moveTo(e.x, e.y)
                bounds.set(e.x, e.y, e.x, e.y)
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                if (!drawing) return true
                path.lineTo(e.x, e.y)
                bounds.union(e.x, e.y)
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!drawing) return true
                drawing = false
                val rect = RectF(bounds)
                // 轨迹留着当选中框，翻译完再圈时重画
                if (e.actionMasked == MotionEvent.ACTION_UP) onCircled(rect)
            }
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawPath(path, glow)
        canvas.drawPath(path, paint)
    }
}

/**
 * 默认助手入口：用户把 Aperio 设为默认助手后，长按底部横条/主页键
 * 系统调这里，直接进圈选翻译。没设为默认助手时用悬浮球小窗触发。
 */
class CircleAssistantService : VoiceInteractionService()

class CircleAssistantSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession =
        CircleAssistantSession(this)
}

class CircleAssistantSession(ctx: Context) : VoiceInteractionSession(ctx) {
    private val appCtx = ctx.applicationContext
    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        val (ok, msg) = CircleTranslateService.start(appCtx)
        if (!ok) Toast.makeText(appCtx, msg, Toast.LENGTH_LONG).show()
        finish()
    }
}

/** 助手服务要求的识别服务占位：圈选翻译不用它，真语音走系统识别。 */
class CircleRecognitionService : RecognitionService() {
    override fun onStartListening(intent: Intent?, callback: Callback?) {
        runCatching { callback?.error(SpeechRecognizer.ERROR_CLIENT) }
    }
    override fun onCancel(callback: Callback?) {}
    override fun onStopListening(callback: Callback?) {}
}
