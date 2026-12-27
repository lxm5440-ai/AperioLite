package com.xlm.aperiolite.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Aperio 光点：轻量的玻璃能量核心。
 * 保留 FloatingDot 使用的 edgeMode / sideRight / busy 接口。
 */
internal class GlassOrbView(ctx: Context) : View(ctx) {
    var edgeMode = true
        set(value) {
            if (field == value) return
            phase = currentPhase()
            field = value
            phaseStartAt = if (value || !isAttachedToWindow) 0L else
                android.os.SystemClock.uptimeMillis() -
                    (phase * PHASE_PERIOD_MS).toLong()
            invalidate()
        }

    var sideRight = true
    var style: String = "halo"
        set(value) { val next = value.takeIf { it in setOf("core", "halo", "spark", "image") } ?: "halo"; if (field != next) { field = next; invalidate() } }
    var tintColor: Int = Color.rgb(92, 190, 255)
        set(value) { if (field != value) { field = value; invalidate() } }
    var accentColor: Int = Color.rgb(184, 230, 255)
        set(value) { if (field != value) { field = value; invalidate() } }
    var opacity: Float = 0.96f
        set(value) { val next = value.coerceIn(0.55f, 1f); if (field != next) { field = next; invalidate() } }

    var glowStrength: Float = 0.72f
        set(value) { val next = value.coerceIn(0f, 1f); if (field != next) { field = next; invalidate() } }
    var motionSpeed: Float = 1f
        set(value) { val next = value.coerceIn(0f, 2f); if (field != next) { field = next; invalidate() } }
    var coreScale: Float = 1f
        set(value) { val next = value.coerceIn(0.65f, 1.35f); if (field != next) { field = next; invalidate() } }
    var customImage: Bitmap? = null
        set(value) { if (field !== value) { field = value; invalidate() } }
    var imageShape: String = "circle"
        set(value) {
            val next = value.takeIf { it in setOf("circle", "squircle", "square", "silhouette") } ?: "circle"
            if (field != next) { field = next; invalidate() }
        }
    var imageRing: Boolean = true
        set(value) { if (field != value) { field = value; invalidate() } }
    var busy = false
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }
    var activityState: OrbActivityState = OrbActivityState.IDLE
        set(value) {
            if (field == value) return
            field = value
            busy = value.active
            invalidate()
        }


    private var phase = 0f
    private var phaseStartAt = 0L

    private fun currentPhase(): Float {
        if (edgeMode || phaseStartAt == 0L) return phase
        val elapsed = android.os.SystemClock.uptimeMillis() - phaseStartAt
        return ((elapsed % PHASE_PERIOD_MS).toFloat() / PHASE_PERIOD_MS)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!edgeMode && phaseStartAt == 0L) {
            phaseStartAt = android.os.SystemClock.uptimeMillis() -
                (phase * PHASE_PERIOD_MS).toLong()
            invalidate()
        }
    }

    override fun onDetachedFromWindow() {
        phase = currentPhase()
        phaseStartAt = 0L
        super.onDetachedFromWindow()
    }

    private val halo = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glass = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val core = Paint(Paint.ANTI_ALIAS_FLAG)
    private val specular = Paint(Paint.ANTI_ALIAS_FLAG)
    private val orbit = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val spark = Paint(Paint.ANTI_ALIAS_FLAG)
    private val busySpark = Paint(Paint.ANTI_ALIAS_FLAG)

    private val bounds = RectF()
    private val arcBounds = RectF()
    private val path = Path()

    private fun stateTint(): Int = when (activityState) {
        OrbActivityState.LISTENING -> Color.rgb(76, 220, 205)
        OrbActivityState.EXECUTING -> Color.rgb(86, 166, 255)
        OrbActivityState.WAITING_CONFIRMATION -> Color.rgb(255, 190, 82)
        OrbActivityState.SPEAKING -> Color.rgb(174, 139, 255)
        OrbActivityState.ERROR -> Color.rgb(255, 105, 112)
        OrbActivityState.IDLE, OrbActivityState.THINKING -> tintColor
    }

    private fun tint(factor: Float, alpha: Int = 255): Int {
        val hsv = FloatArray(3)
        Color.colorToHSV(stateTint(), hsv)
        hsv[1] = (hsv[1] * 0.92f).coerceIn(0f, 1f)
        hsv[2] = (hsv[2] * factor).coerceIn(0.12f, 1f)
        return Color.HSVToColor((alpha * opacity).toInt().coerceIn(0, 255), hsv)
    }

    private fun accentTint(factor: Float, alpha: Int = 255): Int {
        if (activityState != OrbActivityState.IDLE &&
            activityState != OrbActivityState.THINKING) return tint(factor, alpha)
        val hsv = FloatArray(3)
        Color.colorToHSV(accentColor, hsv)
        hsv[1] = (hsv[1] * 0.92f).coerceIn(0f, 1f)
        hsv[2] = (hsv[2] * factor).coerceIn(0.12f, 1f)
        return Color.HSVToColor((alpha * opacity).toInt().coerceIn(0, 255), hsv)
    }

    private fun white(alpha: Int): Int =
        Color.argb((alpha * opacity).toInt().coerceIn(0, 255), 255, 255, 255)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        if (!edgeMode) phase = currentPhase()

        val size = min(w, h)
        val radius = if (edgeMode) size * 0.465f else size * 0.405f
        val cx = when {
            !edgeMode -> w * 0.5f
            sideRight -> w - radius * 0.72f
            else -> radius * 0.72f
        }
        val cy = h * 0.5f
        val motion = phase * (Math.PI * 2.0).toFloat() * motionSpeed
        val breathe = if (edgeMode) 0f else
            (sin(motion.toDouble()) * if (activityState == OrbActivityState.LISTENING) 0.055 else 0.025).toFloat()
        val coreRadius = radius * (0.49f + breathe) * coreScale
        // motion already includes the user-selected speed; do not apply it twice.
        val orbitAngle = motion * activityState.orbitSpeed

        // 自定义图片光点（支持二次元/卡通/头像，带可选裁剪形状与外圈能量环）
        val img = customImage
        if (style == "image" && img != null && !img.isRecycled) {
            val drawR = min(radius * 0.90f * coreScale, min(w, h) * 0.45f)
            if (imageRing && glowStrength > 0.02f) {
                val glowR = min(drawR * 1.24f, min(w, h) * 0.5f)
                halo.shader = RadialGradient(
                    cx, cy, glowR,
                    intArrayOf(
                        tint(1.15f, (95 * glowStrength).toInt()),
                        accentTint(1.05f, (60 * glowStrength).toInt()),
                        Color.TRANSPARENT
                    ),
                    floatArrayOf(0f, 0.55f, 1f),
                    Shader.TileMode.CLAMP
                )
                canvas.drawCircle(cx, cy, glowR, halo)
            }
            val dst = RectF(cx - drawR, cy - drawR, cx + drawR, cy + drawR)
            val corner = when (imageShape) {
                "squircle" -> drawR * 0.44f
                "square" -> drawR * 0.16f
                else -> drawR
            }
            val silhouette = imageShape == "silhouette"
            path.reset()
            path.addRoundRect(dst, corner, corner, Path.Direction.CW)
            canvas.save()
            if (!silhouette) canvas.clipPath(path)
            val srcRect = if (silhouette) Rect(0, 0, img.width, img.height) else {
                val srcSize = min(img.width, img.height)
                val sx = (img.width - srcSize) / 2
                val sy = (img.height - srcSize) / 2
                Rect(sx, sy, sx + srcSize, sy + srcSize)
            }
            specular.shader = null
            specular.alpha = (255 * opacity).toInt().coerceIn(0, 255)
            specular.isFilterBitmap = true
            canvas.drawBitmap(img, srcRect, dst, specular)
            canvas.restore()
            if (imageRing) {
                rim.shader = null
                rim.strokeWidth = max(1.6f, drawR * 0.065f)
                rim.color = if (activityState.active) tint(1.25f, 235) else accentTint(1.3f, 210)
                if (silhouette) canvas.drawCircle(cx, cy, drawR * 1.08f, rim)
                else canvas.drawRoundRect(dst, corner, corner, rim)
                if (!edgeMode) {
                    val arcR = min(drawR * 1.08f, min(w, h) * 0.485f)
                    arcBounds.set(cx - arcR, cy - arcR, cx + arcR, cy + arcR)
                    orbit.shader = null
                    orbit.strokeWidth = max(1.4f, drawR * 0.045f)
                    orbit.color = white(if (busy) 235 else 155)
                    canvas.drawArc(
                        arcBounds,
                        -120f + Math.toDegrees(orbitAngle.toDouble()).toFloat(),
                        88f,
                        false,
                        orbit
                    )
                }
            }
            if (isShown && !edgeMode && imageRing) postInvalidateDelayed(if (busy) 42L else 95L)
            return
        }

        // 两种可选形态：星环能量与星芒粒子；默认使用星环，不再只是单颗球。
        if (style == "halo") {
            val ring = min(radius * 0.96f, min(w, h) * 0.48f)
            val glow = min(ring * 1.25f, min(w, h) * 0.5f)
            halo.shader = RadialGradient(cx, cy, glow,
                intArrayOf(tint(1.2f, (105 * glowStrength).toInt()), accentTint(1.05f, (70 * glowStrength).toInt()), tint(0.75f, (35 * glowStrength).toInt()), Color.TRANSPARENT),
                floatArrayOf(0f, 0.34f, 0.68f, 1f), Shader.TileMode.CLAMP)
            canvas.drawCircle(cx, cy, glow, halo)
            rim.shader = null
            rim.strokeWidth = max(1.7f, radius * 0.07f)
            rim.color = accentTint(1.3f, 210)
            canvas.drawCircle(cx, cy, ring * 0.78f, rim)
            rim.strokeWidth = max(1f, radius * 0.025f)
            rim.color = white(175)
            canvas.drawCircle(cx, cy, ring * 0.98f, rim)
            arcBounds.set(cx - ring, cy - ring, cx + ring, cy + ring)
            orbit.shader = null
            orbit.strokeWidth = max(1.4f, radius * 0.045f)
            orbit.color = accentTint(1.45f, if (busy) 245 else 165)
            canvas.drawArc(arcBounds, -125f + Math.toDegrees(orbitAngle.toDouble()).toFloat(),
                105f, false, orbit)
            core.shader = RadialGradient(cx - radius * 0.12f, cy - radius * 0.16f,
                radius * 0.52f, intArrayOf(white(250), accentTint(1.55f, 255),
                    tint(0.58f, 245)), floatArrayOf(0f, 0.35f, 1f),
                Shader.TileMode.CLAMP)
            canvas.drawCircle(cx, cy, radius * 0.34f, core)
            if (busy) {
                busySpark.color = white(245)
                canvas.drawCircle(cx + cos(orbitAngle.toDouble()).toFloat() * ring,
                    cy + sin(orbitAngle.toDouble()).toFloat() * ring,
                    max(2f, radius * 0.07f), busySpark)
            }
            if (isShown && !edgeMode) postInvalidateDelayed(if (busy) 42L else 90L)
            return
        }
        if (style == "spark") {
            halo.shader = RadialGradient(cx, cy, radius * 1.12f,
                intArrayOf(tint(1.25f, (105 * glowStrength).toInt()), accentTint(1.05f, (72 * glowStrength).toInt()), tint(0.72f, (30 * glowStrength).toInt()), Color.TRANSPARENT),
                floatArrayOf(0f, 0.32f, 0.68f, 1f), Shader.TileMode.CLAMP)
            canvas.drawCircle(cx, cy, radius * 1.12f, halo)
            rim.shader = null
            rim.strokeWidth = max(1.6f, radius * 0.065f)
            rim.color = accentTint(1.35f, 220)
            for (i in 0 until 8) {
                val a = (Math.PI * 2.0 * i / 8.0).toFloat()
                val inner = radius * if (i % 2 == 0) 0.34f else 0.49f
                val outer = radius * if (i % 2 == 0) 0.98f else 0.76f
                canvas.drawLine(
                    cx + cos(a.toDouble()).toFloat() * inner,
                    cy + sin(a.toDouble()).toFloat() * inner,
                    cx + cos(a.toDouble()).toFloat() * outer,
                    cy + sin(a.toDouble()).toFloat() * outer, rim)
            }
            core.shader = RadialGradient(cx - radius * 0.12f, cy - radius * 0.16f,
                radius * 0.5f, intArrayOf(white(255), accentTint(1.5f, 255),
                    tint(0.52f, 245)), floatArrayOf(0f, 0.42f, 1f),
                Shader.TileMode.CLAMP)
            canvas.drawCircle(cx, cy, radius * 0.34f, core)
            specular.shader = RadialGradient(cx - radius * 0.22f,
                cy - radius * 0.25f, radius * 0.3f,
                intArrayOf(white(180), Color.TRANSPARENT),
                floatArrayOf(0f, 1f), Shader.TileMode.CLAMP)
            canvas.drawCircle(cx, cy, radius * 0.28f, specular)
            if (busy) {
                busySpark.color = white(245)
                canvas.drawCircle(cx + cos(orbitAngle.toDouble()).toFloat() * radius,
                    cy + sin(orbitAngle.toDouble()).toFloat() * radius,
                    max(2f, radius * 0.075f), busySpark)
            }
            if (isShown && !edgeMode) postInvalidateDelayed(if (busy) 42L else 90L)
            return
        }

        // 柔和外发光，边缘状态自动裁在可见区域内。
        val available = min(
            min(cx, w - cx).coerceAtLeast(0f),
            min(cy, h - cy).coerceAtLeast(0f)
        )
        val haloRadius = min(radius * (0.72f + glowStrength * 0.55f), available)
        if (haloRadius > 2f) {
            halo.shader = RadialGradient(
                cx, cy, haloRadius,
                intArrayOf(tint(1.18f, (100 * glowStrength).toInt()), accentTint(1.08f, (68 * glowStrength).toInt()), tint(0.82f, (42 * glowStrength).toInt()), Color.TRANSPARENT),
                floatArrayOf(0f, 0.34f, 0.68f, 1f), Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, haloRadius, halo)
        }

        // 核心玻璃球：深色外缘到明亮中心的多层折射。
        glass.shader = RadialGradient(
            cx - coreRadius * 0.28f, cy - coreRadius * 0.34f,
            coreRadius * 1.62f,
            intArrayOf(
                white(245), tint(1.22f, 250),
                tint(0.76f, 248), tint(0.36f, 235)
            ),
            floatArrayOf(0f, 0.25f, 0.68f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, coreRadius * 1.12f, glass)

        // 玻璃球外沿的细亮边，不再使用厚重的实心圆环。
        rim.shader = null
        rim.strokeWidth = max(1.1f, radius * 0.035f)
        rim.color = white(175)
        canvas.drawCircle(cx, cy, radius * 0.83f, rim)
        rim.strokeWidth = max(1f, radius * 0.018f)
        rim.color = accentTint(1.45f, 190)
        canvas.drawCircle(cx, cy, radius * 0.91f, rim)

        // 不完整的双层轨道，制造精致的仪表感。
        arcBounds.set(
            cx - radius * 0.99f, cy - radius * 0.99f,
            cx + radius * 0.99f, cy + radius * 0.99f
        )
        orbit.shader = null
        orbit.strokeWidth = max(1.5f, radius * 0.045f)
        orbit.color = accentTint(1.25f, if (busy) 220 else 135)
        canvas.drawArc(arcBounds, -208f + Math.toDegrees(orbitAngle.toDouble()).toFloat(),
            104f, false, orbit)
        orbit.strokeWidth = max(1f, radius * 0.022f)
        orbit.color = white(105)
        canvas.drawArc(arcBounds, 28f - Math.toDegrees(orbitAngle.toDouble()).toFloat() * 0.42f,
            58f, false, orbit)

        // 三颗微光粒子沿轨道运动，工作时速度和亮度提升。
        val particleCount = 3
        for (i in 0 until particleCount) {
            val a = orbitAngle + i * (Math.PI * 2.0 / particleCount).toFloat()
            val px = cx + cos(a.toDouble()).toFloat() * radius * 0.99f
            val py = cy + sin(a.toDouble()).toFloat() * radius * 0.99f
            spark.color = accentTint(1.55f, if (busy) 250 else 190)
            canvas.drawCircle(px, py, max(1.3f, radius * 0.045f), spark)
        }

        // 内部光核和偏移高光，让球体更像有厚度的玻璃材质。
        core.shader = RadialGradient(
            cx - coreRadius * 0.22f, cy - coreRadius * 0.28f,
            coreRadius * 1.18f,
            intArrayOf(
                white(255), accentTint(1.55f, 255),
                tint(0.98f, 250), tint(0.48f, 240)
            ),
            floatArrayOf(0f, 0.22f, 0.62f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, coreRadius * 0.78f, core)

        specular.shader = RadialGradient(
            cx - coreRadius * 0.34f, cy - coreRadius * 0.43f,
            coreRadius * 0.76f,
            intArrayOf(white(175), white(35), Color.TRANSPARENT),
            floatArrayOf(0f, 0.46f, 1f), Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, coreRadius * 0.78f, specular)

        // 工作状态显示一枚流动的亮点，待机不闪烁。
        if (busy) {
            val a = orbitAngle * 1.4f
            val bx = cx + cos(a.toDouble()).toFloat() * radius * 1.08f
            val by = cy + sin(a.toDouble()).toFloat() * radius * 1.08f
            busySpark.color = white(245)
            canvas.drawCircle(bx, by, max(2f, radius * 0.075f), busySpark)
        }

        if (isShown && !edgeMode) {
            postInvalidateDelayed(if (busy) 42L else 90L)
        }
    }

    private companion object {
        const val PHASE_PERIOD_MS = 9_600L
    }
}
