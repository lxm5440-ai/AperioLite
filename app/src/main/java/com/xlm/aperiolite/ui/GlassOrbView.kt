package com.xlm.aperiolite.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import kotlin.math.max

/** 云朵流光玻璃：几团圆弧拼成云形，半透明蓝粉渐变+高光+细白边；
 *  贴边时整朵云往屏幕外移，只露一截云边，点一下整朵弹出。 */
internal class GlassOrbView(ctx: Context) : View(ctx) {
    var edgeMode = true
        set(v) {
            if (field == v) return
            // 贴边冻结当前相位、展开时从冻结处续走，
            // 流光不因切贴边/展开跳一截
            if (v) phase = currentPhase()
            field = v
            // 未挂载时不走时钟，挂上时 onAttached 再起表，
            // 离屏时长不算进相位
            phaseStartAt = if (v || !isAttachedToWindow) 0L else
                android.os.SystemClock.uptimeMillis() -
                    (phase * PHASE_PERIOD_MS).toLong()
            invalidate()
        }
    var sideRight = true
    var busy = false
    private var phase = 0f
    // 流光相位时间驱动：以前每画一帧 phase += 0.012，
    // 速度被帧率/重绘频率绑死（多一次 invalidate 就快一截、
    // 掉帧就变慢）。现在按时钟算相位，周期与旧版等速：
    // 旧版 140ms 一帧、每帧 0.012，一圈约 11.7 秒。
    private var phaseStartAt = 0L

    private fun currentPhase(): Float {
        if (edgeMode || phaseStartAt == 0L) return phase
        val elapsed = android.os.SystemClock.uptimeMillis() -
            phaseStartAt
        return ((elapsed % PHASE_PERIOD_MS).toFloat() /
            PHASE_PERIOD_MS)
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
        // 摘下时冻结相位，重新挂上不按离屏时长跳相位
        phase = currentPhase()
        phaseStartAt = 0L
        super.onDetachedFromWindow()
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }
    private val shine = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    // 每帧复用，不在 onDraw 里新建 Paint/Path/RectF/颜色数组造 GC 压力
    private val tmpRect = RectF()
    private val sparklePath = Path()
    private val inkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(200, 70, 90, 120)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val cheekPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(110, 255, 150, 190)
    }
    private val starPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val busyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(240, 255, 196, 107)
    }
    private val fillColors = intArrayOf(
        Color.argb(165, 205, 238, 255), Color.argb(205, 110, 185, 242),
        Color.argb(180, 255, 195, 225), Color.argb(215, 140, 215, 255))
    private val fillStops = floatArrayOf(0f, 0.42f, 0.72f, 1f)
    private val glowColors = intArrayOf(
        Color.argb(80, 150, 210, 255), Color.argb(36, 255, 180, 220),
        Color.argb(0, 255, 180, 220))
    private val shineColors = intArrayOf(
        Color.argb(220, 255, 255, 255), Color.argb(70, 255, 255, 255),
        Color.argb(0, 255, 255, 255))
    private val flowColors = intArrayOf(
        Color.argb(0, 255, 180, 220), Color.argb(120, 255, 180, 220),
        Color.argb(0, 255, 180, 220))
    private val glowStops = floatArrayOf(0f, 0.6f, 1f)
    private val shineStops = floatArrayOf(0f, 0.45f, 1f)

    /** 云形路径：在 (x,y,w,h) 盒子里用大小圆团+平底拼一朵云。 */
    private fun cloudPath(x: Float, y: Float, w: Float, h: Float): Path {
        path.reset()
        val base = y + h * 0.92f
        // 从左下平底起，逆时针绕云团：左小团→中大团→右团→右下
        path.moveTo(x + w * 0.18f, base)
        tmpRect.set(x, y + h * 0.38f, x + w * 0.42f, base)
        path.arcTo(tmpRect, 90f, 180f, false)                   // 左团
        tmpRect.set(x + w * 0.24f, y, x + w * 0.76f, y + h * 0.88f)
        path.arcTo(tmpRect, 180f, 180f, false)                  // 中大团
        tmpRect.set(x + w * 0.58f, y + h * 0.30f, x + w, base)
        path.arcTo(tmpRect, 180f, 270f, false)                  // 右团绕到底，平底收口
        path.lineTo(x + w * 0.18f, base)
        path.close()
        return path
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0 || h <= 0) return
        if (!edgeMode) phase = currentPhase()
        // 贴边：把整朵云按完整尺寸画、往屏幕外推，只露云边一截
        val cloudW = if (edgeMode) h * 1.55f else w - 3f
        val cloudH = if (edgeMode) h - 4f else h - 3f
        val cx0 = when {
            !edgeMode -> 1.5f
            sideRight -> w - cloudW * 0.30f   // 云身在屏外，左云边露出来
            else -> -cloudW * 0.70f           // 云身在屏外，右云边露出来
        }
        // 桌宠式轻轻上下浮动
        val bob = if (edgeMode) 0f
            else (Math.sin(phase * Math.PI * 2) * cloudH * 0.045).toFloat()
        val cy0 = (h - cloudH) / 2f + bob
        val shift = (phase - 0.5f) * cloudW * 1.4f
        fill.shader = LinearGradient(
            cx0 - cloudW * 0.3f + shift, cy0,
            cx0 + cloudW * 1.3f + shift, cy0 + cloudH,
            fillColors, fillStops,
            Shader.TileMode.CLAMP
        )
        stroke.color = Color.argb(225, 255, 255, 255)
        stroke.strokeWidth = max(1f, cloudH * 0.045f)
        val cloud = cloudPath(cx0, cy0, cloudW, cloudH)
        // 柔光晕：云后一圈蓝粉光，桌宠陪伴感。半径必须在视图边界内
        // 淡到全透明：以前光晕比窗口大、被窗口矩形硬切，云朵后面
        // 衬出一块半透明方框（2026-12-16 用户截图）。贴边时云心
        // 靠近窗口边，光晕自动收小到看不见，宁可没光晕不要方框
        val glowCx = cx0 + cloudW * 0.5f
        val glowCy = cy0 + cloudH * 0.55f
        val glowR = minOf(glowCx, w - glowCx, glowCy, h - glowCy)
        if (glowR > 2f) {
            shine.shader = RadialGradient(
                glowCx, glowCy, glowR,
                glowColors, glowStops, Shader.TileMode.CLAMP)
            canvas.drawCircle(glowCx, glowCy, glowR, shine)
        }
        canvas.drawPath(cloud, fill)
        // 玻璃高光：云顶一团柔光，裁在云形里
        canvas.save()
        canvas.clipPath(cloud)
        shine.shader = RadialGradient(
            cx0 + cloudW * 0.38f, cy0 + cloudH * 0.22f, cloudW * 0.55f,
            shineColors, shineStops, Shader.TileMode.CLAMP)
        canvas.drawRect(cx0, cy0, cx0 + cloudW, cy0 + cloudH, shine)
        // 底部一抹粉色流光，随 phase 慢慢流动
        shine.shader = LinearGradient(
            cx0 + shift, cy0 + cloudH, cx0 + cloudW + shift, cy0 + cloudH * 0.4f,
            flowColors, null, Shader.TileMode.CLAMP)
        canvas.drawRect(cx0, cy0, cx0 + cloudW, cy0 + cloudH, shine)
        canvas.restore()
        canvas.drawPath(cloud, stroke)
        if (!edgeMode) drawFace(canvas, cx0, cy0, cloudW, cloudH)
        if (busy) {
            val bx = if (edgeMode) w / 2f else cx0 + cloudW * 0.78f
            canvas.drawCircle(bx, cy0 + cloudH * 0.24f,
                max(2f, cloudH * 0.11f), busyPaint)
        }
        // 流光动画只在完整云朵可见时低频刷新；贴边静止，
        // 不为一截云边反复重绘渐变抢帧耗电。相位已按时钟
        // 推进，200ms 一帧（5fps）速度与旧版一致，慢速
        // 浮动/流光观感基本不变，重绘次数少约三成
        if (isShown && !edgeMode) postInvalidateDelayed(200)
    }

    /** 桌宠脸：闭眼弯弯 + 粉腮红 + 小嘴 + 星光点缀（预览图同款）。 */
    private fun drawFace(canvas: Canvas, x: Float, y: Float, w: Float, h: Float) {
        val ink = inkPaint.apply { strokeWidth = max(1.2f, h * 0.05f) }
        val eyeY = y + h * 0.58f
        val eyeR = w * 0.055f
        // 两只闭眼：向下弯的小弧
        tmpRect.set(x + w * 0.34f - eyeR, eyeY - eyeR,
            x + w * 0.34f + eyeR, eyeY + eyeR)
        canvas.drawArc(tmpRect, 15f, 150f, false, ink)
        tmpRect.set(x + w * 0.62f - eyeR, eyeY - eyeR,
            x + w * 0.62f + eyeR, eyeY + eyeR)
        canvas.drawArc(tmpRect, 15f, 150f, false, ink)
        // 小嘴
        tmpRect.set(x + w * 0.455f, y + h * 0.60f,
            x + w * 0.505f, y + h * 0.68f)
        canvas.drawArc(tmpRect, 20f, 140f, false, ink)
        // 粉腮红
        tmpRect.set(x + w * 0.20f, y + h * 0.60f,
            x + w * 0.32f, y + h * 0.72f)
        canvas.drawOval(tmpRect, cheekPaint)
        tmpRect.set(x + w * 0.64f, y + h * 0.60f,
            x + w * 0.76f, y + h * 0.72f)
        canvas.drawOval(tmpRect, cheekPaint)
        // 星光：右上和左上各一颗四角星，随流光闪
        val tw = 0.55f + 0.45f * Math.sin(phase * Math.PI * 2).toFloat()
        val star = starPaint.apply {
            color = Color.argb((200 * tw).toInt(), 255, 255, 255)
        }
        fun sparkle(cx: Float, cy: Float, r: Float) {
            val sp = sparklePath.apply { reset() }
            sp.moveTo(cx, cy - r); sp.lineTo(cx + r * 0.28f, cy - r * 0.28f)
            sp.lineTo(cx + r, cy); sp.lineTo(cx + r * 0.28f, cy + r * 0.28f)
            sp.lineTo(cx, cy + r); sp.lineTo(cx - r * 0.28f, cy + r * 0.28f)
            sp.lineTo(cx - r, cy); sp.lineTo(cx - r * 0.28f, cy - r * 0.28f)
            sp.close()
            canvas.drawPath(sp, star)
        }
        sparkle(x + w * 0.86f, y + h * 0.20f, h * 0.13f)
        sparkle(x + w * 0.12f, y + h * 0.30f, h * 0.09f)
    }

    private companion object {
        /** 流光一圈时长：与旧版 140ms/帧 × 0.012 步进等速。 */
        const val PHASE_PERIOD_MS = 11_667L
    }
}
