package com.xlm.aperiolite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xlm.aperiolite.core.AssistantDecision

@Composable
internal fun AssistantDecisionCard(
    card: AssistantDecision.Card,
    enabled: Boolean = true,
    onSelect: (AssistantDecision.Option) -> Unit
) {
    var selected by remember(card) { mutableStateOf<String?>(null) }
    val canSelect = enabled && selected == null
    Column(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xFFF4F7FC))
            .border(1.dp, Color(0xFFD5DFEC), RoundedCornerShape(16.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(card.title, color = Color(0xFF172B45), fontSize = 15.sp,
            fontWeight = FontWeight.Bold)
        if (card.context.isNotBlank()) {
            Text(card.context, color = Color(0xFF53657B), fontSize = 12.sp,
                lineHeight = 17.sp)
        }
        card.options.forEach { option ->
            val isSelected = selected == option.label
            Column(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (isSelected) Color(0xFFE2EEFF) else Color.White)
                    .border(1.dp, if (isSelected) Color(0xFF3979C9)
                        else Color(0xFFDCE4EE), RoundedCornerShape(12.dp))
                    .clickable(enabled = canSelect) {
                        selected = option.label
                        onSelect(option)
                    }
                    .padding(horizontal = 12.dp, vertical = 10.dp)
            ) {
                Row {
                    Text(option.label, color = Color(0xFF17365D),
                        fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                            if (isSelected || !enabled) {
                        Spacer(Modifier.weight(1f))
                        Text(if (isSelected) "已选择" else "已继续对话",
                            color = Color(0xFF2768B2), fontSize = 11.sp)
                    }
                }
                Spacer(Modifier.height(3.dp))
                Text(option.effect, color = Color(0xFF58697C),
                    fontSize = 12.sp, lineHeight = 17.sp)
            }
        }
    }
}
