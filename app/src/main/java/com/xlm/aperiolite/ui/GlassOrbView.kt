package com.xlm.aperiolite.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.view.View
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * 蓝色 AI 能量光点：中心光核、玻璃环与环绕粒子。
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
    var tintColor: Int = Color.rgb(64, 160, 255)
        set(value) { if (field != value) { field = value; invalidate() } }
    var opacity: Float = 0.94f
        set(value) { val next = value.coerceIn(0.55f, 1f); if (field != next) { field = next; invalidate() } }
    var busy = false
        set(value) {
            if (field == value) return
            field = value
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

    private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val core = Paint(Paint.ANTI_ALIAS_FLAG)
    private val highlight = Paint(Paint.ANTI_ALIAS_FLAG)
    private val particle = Paint(Paint.ANTI_ALIAS_FLAG)
    private val busyDot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(125, 220, 255)
    }

    private fun tint(factor: Float, alpha: Int = 255): Int {
        val hsv = FloatArray(3)
        Color.colorToHSV(tintColor, hsv)
        hsv[1] = (hsv[1] * if (factor < 0.8f) 1.12f else 0.9f)
            .coerceIn(0f, 1f)
        hsv[2] = (hsv[2] * factor).coerceIn(0.12f, 1f)
        return Color.HSVToColor((alpha * opacity).toInt().coerceIn(0, 255), hsv)
    }

    private fun white(alpha: Int): Int =
        Color.argb((alpha * opacity).toInt().coerceIn(0, 255),
            255, 255, 255)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        if (!edgeMode) phase = currentPhase()

        val size = min(w, h)
        val radius = if (edgeMode) size * 0.46f else size * 0.405f
        val cx = when {
            !edgeMode -> w * 0.5f
            sideRight -> w - radius * 0.72f
            else -> radius * 0.72f
        }
        val cy = h * 0.5f
        val pulse = if (edgeMode) 0f else
            (sin(phase * Math.PI * 2.0) * 0.035).toFloat()
        val coreRadius = radius * (0.43f + pulse)
        val rotation = phase * (Math.PI * 2.0).toFloat()

        // 外围柔光只在窗口内部绘制，避免贴边时出现矩形光晕。
        val available = min(
            min(cx, w - cx).coerceAtLeast(0f),
            min(cy, h - cy).coerceAtLeast(0f)
        )
        val haloRadius = min(radius * 1.12f, available)
        if (haloRadius > 2f) {
            glow.shader = RadialGradient(
                cx, cy, haloRadius,
                intArrayOf(
                    tint(1.12f, 108),
                    tint(0.78f, 52),
                    Color.TRANSPARENT
                ),
                floatArrayOf(0f, 0.58f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, haloRadius, glow)
        }

        // 玻璃外环。
        ring.shader = null
        ring.strokeWidth = max(2.4f, radius * 0.13f)
        ring.color = tint(1.02f, 205)
        canvas.drawCircle(cx, cy, radius * 0.82f, ring)
        ring.strokeWidth = max(1.4f, radius * 0.035f)
        ring.color = white(250)
        canvas.drawCircle(cx, cy, radius * 0.82f, ring)

        // 环上三枚低调的能量粒子；工作时旋转更明显。
        val particleCount = 4
        for (i in 0 until particleCount) {
            val a = rotation * (if (busy) 2.4f else 0.42f) +
                i * (Math.PI * 2.0 / particleCount).toFloat()
            val px = cx + cos(a.toDouble()).toFloat() * radius * 0.82f
            val py = cy + sin(a.toDouble()).toFloat() * radius * 0.82f
            particle.color = if (busy) tint(1.24f, 235)
                else tint(1.08f, 250)
            canvas.drawCircle(px, py, max(1.4f, radius * 0.055f), particle)
        }

        // 蓝白中心光核。
        core.shader = RadialGradient(
            cx - coreRadius * 0.18f,
            cy - coreRadius * 0.2f,
            coreRadius * 1.55f,
            intArrayOf(
                white(255),
                tint(1.42f, 255),
                tint(0.78f, 255),
                tint(0.48f, 245)
            ),
            floatArrayOf(0f, 0.28f, 0.72f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, coreRadius, core)

        // 顶部玻璃反光。
        highlight.shader = RadialGradient(
            cx - coreRadius * 0.28f,
            cy - coreRadius * 0.36f,
            coreRadius * 0.9f,
            intArrayOf(
                white(145),
                white(32),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.48f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, coreRadius, highlight)

        busyDot.color = tint(1.3f, 255)
        if (busy) {
            val a = rotation * 2.4f
            val bx = cx + cos(a.toDouble()).toFloat() * radius * 1.02f
            val by = cy + sin(a.toDouble()).toFloat() * radius * 1.02f
            canvas.drawCircle(bx, by, max(2f, radius * 0.095f), busyDot)
        }

        // 贴边状态静止；展开时待机慢呼吸，工作状态提高刷新率。
        if (isShown && !edgeMode) {
            postInvalidateDelayed(if (busy) 48L else 120L)
        }
    }

    private companion object {
        const val PHASE_PERIOD_MS = 11_667L
    }
}
