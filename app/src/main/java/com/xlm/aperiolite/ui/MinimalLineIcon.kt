package com.xlm.aperiolite.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Small, consistent outline symbols used by the attachment sheet. */
@Composable
internal fun MinimalLineIcon(kind: String, size: Dp = 24.dp, tint: Color = Color(0xFF52677D)) {
    Canvas(Modifier.size(size)) {
        val sw = 1.7.dp.toPx()
        val w = this.size.width
        val h = this.size.height
        fun line(x1: Float, y1: Float, x2: Float, y2: Float) {
            drawLine(tint, Offset(x1 * w, y1 * h), Offset(x2 * w, y2 * h),
                sw, cap = androidx.compose.ui.graphics.StrokeCap.Round)
        }
        when (kind) {
            "camera" -> {
                drawRoundRect(tint, Offset(w * .12f, h * .27f),
                    androidx.compose.ui.geometry.Size(w * .76f, h * .57f),
                    CornerRadius(w * .09f), style = Stroke(sw))
                drawRoundRect(tint, Offset(w * .29f, h * .17f),
                    androidx.compose.ui.geometry.Size(w * .25f, h * .12f),
                    CornerRadius(w * .035f), style = Stroke(sw))
                drawCircle(tint, w * .16f, Offset(w * .5f, h * .55f),
                    style = Stroke(sw))
            }
            "photo" -> {
                drawRoundRect(tint, Offset(w * .10f, h * .14f),
                    androidx.compose.ui.geometry.Size(w * .80f, h * .72f),
                    CornerRadius(w * .08f), style = Stroke(sw))
                drawCircle(tint, w * .075f, Offset(w * .69f, h * .34f))
                line(.18f, .72f, .42f, .48f)
                line(.42f, .48f, .57f, .62f)
                line(.57f, .62f, .70f, .49f)
                line(.70f, .49f, .83f, .66f)
            }
            "video" -> {
                drawRoundRect(tint, Offset(w * .09f, h * .20f),
                    androidx.compose.ui.geometry.Size(w * .58f, h * .60f),
                    CornerRadius(w * .08f), style = Stroke(sw))
                line(.69f, .39f, .91f, .27f)
                line(.91f, .27f, .91f, .73f)
                line(.91f, .73f, .69f, .61f)
                line(.69f, .61f, .69f, .39f)
            }
            else -> {
                drawRoundRect(tint, Offset(w * .19f, h * .10f),
                    androidx.compose.ui.geometry.Size(w * .62f, h * .80f),
                    CornerRadius(w * .06f), style = Stroke(sw))
                line(.61f, .11f, .61f, .34f)
                line(.61f, .34f, .80f, .34f)
                line(.31f, .54f, .69f, .54f)
                line(.31f, .69f, .69f, .69f)
            }
        }
    }
}

/** Vector preview for the three floating-orb appearances. */
@Composable
internal fun FloatingDotStyleGlyph(style: String, selected: Boolean) {
    Canvas(Modifier.size(28.dp)) {
        val tint = if (selected) Color.White else Color(0xFF63758A)
        val sw = 1.5.dp.toPx()
        val cx = size.width / 2f
        val cy = size.height / 2f
        when (style) {
            "halo" -> {
                drawCircle(tint, size.width * .17f, Offset(cx, cy))
                drawOval(tint,
                    topLeft = Offset(size.width * .10f, size.height * .25f),
                    size = androidx.compose.ui.geometry.Size(
                        size.width * .80f, size.height * .50f
                    ),
                    style = Stroke(sw)
                )
                drawCircle(tint, size.width * .045f,
                    Offset(size.width * .18f, size.height * .30f))
                drawCircle(tint, size.width * .045f,
                    Offset(size.width * .82f, size.height * .70f))
            }
            "spark" -> {
                drawCircle(tint, size.width * .12f, Offset(cx, cy))
                drawLine(tint, Offset(cx, size.height * .05f),
                    Offset(cx, size.height * .28f), sw)
                drawLine(tint, Offset(cx, size.height * .72f),
                    Offset(cx, size.height * .95f), sw)
                drawLine(tint, Offset(size.width * .05f, cy),
                    Offset(size.width * .28f, cy), sw)
                drawLine(tint, Offset(size.width * .72f, cy),
                    Offset(size.width * .95f, cy), sw)
                drawCircle(tint, size.width * .045f,
                    Offset(size.width * .22f, size.height * .22f))
                drawCircle(tint, size.width * .045f,
                    Offset(size.width * .78f, size.height * .78f))
            }
            else -> {
                drawCircle(tint, size.width * .37f,
                    Offset(cx, cy), style = Stroke(sw))
                drawCircle(tint, size.width * .19f, Offset(cx, cy))
                drawCircle(tint, size.width * .055f,
                    Offset(size.width * .79f, size.height * .22f))
            }
        }
    }
}
