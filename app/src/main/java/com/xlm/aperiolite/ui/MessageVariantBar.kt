package com.xlm.aperiolite.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 消息变体切换条：‹ 上一版 2/3 下一版 ›。
 * 独立组件，气泡里和截图测试共用；到头停住不绕圈，
 * 按钮区够大不用瞄准。
 */
@Composable
fun MessageVariantBar(current: Int, total: Int,
    accent: Color, muted: Color,
    onStep: (Int) -> Unit) {
    if (total <= 1) return
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("‹ 上一版", color = accent, fontSize = 13.sp,
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .clickable(enabled = current > 0) { onStep(-1) }
                .padding(horizontal = 8.dp, vertical = 4.dp))
        Text((current + 1).toString() + "/" + total,
            color = muted, fontSize = 12.sp)
        Text("下一版 ›", color = accent, fontSize = 13.sp,
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .clickable(enabled = current < total - 1) {
                    onStep(1) }
                .padding(horizontal = 8.dp, vertical = 4.dp))
    }
}
