package com.xlm.aperiolite.ui

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xlm.aperiolite.core.GoalMode

/**
 * 目标模式状态条：有目标才显示一行（状态/轮数/部分/待检查），
 * 没目标不占地方。读 lite 偏好 goal_mode_state，监听变化刷新，
 * 不轮询。状态文字全部来自 GoalMode.statusBarText，不另编。
 */
@Composable
internal fun GoalModeBar(ctx: Context) {
    val sp = remember(ctx) {
        ctx.applicationContext
            .getSharedPreferences("lite", Context.MODE_PRIVATE)
    }
    var raw by remember(sp) {
        mutableStateOf(sp.getString("goal_mode_state", null))
    }
    DisposableEffect(sp) {
        val listener = SharedPreferences
            .OnSharedPreferenceChangeListener { p, key ->
                if (key == "goal_mode_state")
                    raw = p.getString("goal_mode_state", null)
            }
        sp.registerOnSharedPreferenceChangeListener(listener)
        raw = sp.getString("goal_mode_state", null)
        onDispose {
            sp.unregisterOnSharedPreferenceChangeListener(listener)
        }
    }
    val state = remember(raw) { GoalMode.fromJson(raw) } ?: return
    val achieved = state.status == GoalMode.Status.ACHIEVED
    val needsUser = state.status == GoalMode.Status.NEEDS_USER ||
        state.status == GoalMode.Status.QUOTA_WAIT
    Spacer(Modifier.height(4.dp))
    Box(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Color.White.copy(alpha = 0.8f))
            .border(1.dp,
                if (achieved) Color(0xFF4CAF7D)
                else if (needsUser) Color(0xFFE0A23C)
                else Accent.copy(alpha = 0.6f),
                RoundedCornerShape(14.dp))
            .semantics {
                contentDescription = "目标模式状态：" +
                    GoalMode.statusBarText(state)
            }
            .padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
        Text(GoalMode.statusBarText(state) +
            if (state.statusNote.isNotBlank())
                " · " + state.statusNote.take(40) else "",
            color = Ink, fontSize = 12.sp,
            fontWeight = FontWeight.Bold, maxLines = 2,
            overflow = TextOverflow.Ellipsis)
    }
}
