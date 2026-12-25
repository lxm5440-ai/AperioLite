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
