package com.xlm.aperiolite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 长表单骨架：头部和底部操作固定，只有中间内容滚动。
 * 插件导入、快捷编辑、创建供应商共用，避免保存按钮埋在长内容底部，
 * 用户要滑动很久才找得到（2026-12-22 真机导入口腔插件反馈）。
 */
@Composable
internal fun StickyFormColumn(
    modifier: Modifier = Modifier,
    header: (@Composable ColumnScope.() -> Unit)? = null,
    footer: (@Composable ColumnScope.() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(modifier) {
        if (header != null) {
            Column(
                Modifier.padding(start = 22.dp, end = 22.dp, top = 18.dp,
                    bottom = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                content = header)
            HorizontalDivider(color = Color(0xFFE3EDF7))
        }
        Column(
            Modifier.weight(1f, fill = false)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 22.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            content = content)
        if (footer != null) {
            HorizontalDivider(color = Color(0xFFE3EDF7))
            Column(
                Modifier.padding(start = 22.dp, end = 22.dp, top = 10.dp,
                    bottom = 18.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                content = footer)
        }
    }
}

/**
 * 代码插件导入/编辑面板。
 * 顶部固定「保存后启用」开关和保存按钮；长代码默认折叠只露摘要，
 * 点展开后代码框限高、框内滚动；底部固定测试/取消/保存。
 * 导入的插件不用把整份代码滑完才能保存启用。
 */
@Composable
internal fun PluginEditorPanel(
    name: String,
    source: String,
    version: String,
    matchWords: String,
    description: String,
    code: String,
    codeExpanded: Boolean,
    enableOnSave: Boolean,
    busy: Boolean,
    testResult: String,
    onNameChange: (String) -> Unit,
    onMatchWordsChange: (String) -> Unit,
    onDescriptionChange: (String) -> Unit,
    onCodeChange: (String) -> Unit,
    onCodeExpandedChange: (Boolean) -> Unit,
    onEnableOnSaveChange: (Boolean) -> Unit,
    onTest: () -> Unit,
    onSave: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier
) {
    val saveLabel = when {
        busy -> "处理中…"
        enableOnSave -> "保存并启用"
        else -> "保存"
    }
    StickyFormColumn(
        modifier = modifier,
        header = {
            Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) {
                    Text("代码插件", color = Ink, fontSize = 18.sp,
                        fontWeight = FontWeight.Bold, maxLines = 1)
                    Text(name.ifBlank { "未命名插件" } + " · " + source +
                        " · 版本 " + version,
                        color = SubInk, fontSize = 12.sp, maxLines = 1,
                        overflow = TextOverflow.Ellipsis)
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CompactSwitch(checked = enableOnSave,
                        onCheckedChange = onEnableOnSaveChange)
                    Text("保存后启用", color = SubInk, fontSize = 11.sp,
                        maxLines = 1, softWrap = false)
                }
                Button(
                    onClick = onSave,
                    enabled = !busy,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Accent),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.heightIn(min = 44.dp),
                    contentPadding = PaddingValues(
                        horizontal = 14.dp, vertical = 6.dp)
                ) {
                    Text(if (busy) "处理中…" else "保存",
                        maxLines = 1, softWrap = false)
                }
            }
        },
        footer = {
            if (testResult.isNotEmpty()) {
                Text(testResult, color = Ink, fontSize = 13.sp,
                    maxLines = 4, overflow = TextOverflow.Ellipsis)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = onTest,
                    enabled = !busy,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.weight(1f).heightIn(min = 44.dp),
                    contentPadding = PaddingValues(
                        horizontal = 6.dp, vertical = 6.dp)
                ) {
                    Text("测试运行", color = Ink, maxLines = 1,
                        softWrap = false)
                }
                OutlinedButton(
                    onClick = onCancel,
                    enabled = !busy,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.weight(0.8f).heightIn(min = 44.dp),
                    contentPadding = PaddingValues(
                        horizontal = 6.dp, vertical = 6.dp)
                ) {
                    Text("取消", color = Ink, maxLines = 1,
                        softWrap = false)
                }
                Button(
                    onClick = onSave,
                    enabled = !busy,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Accent),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.weight(1.2f).heightIn(min = 44.dp),
                    contentPadding = PaddingValues(
                        horizontal = 6.dp, vertical = 6.dp)
                ) {
                    Text(saveLabel, maxLines = 1, softWrap = false)
                }
            }
        }
    ) {
        Text("代码在本机运行，导入不自动执行；顶部开关决定保存后" +
            "是否立刻启用。host 可用 log/now/openApp/setReminder/" +
            "httpGet/readFile/writeFile，删除/发送/付款/终端不提供。",
            color = SubInk, fontSize = 13.sp)
        OutlinedTextField(name, onNameChange,
            label = { Text("插件名字") },
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp), singleLine = true)
        OutlinedTextField(matchWords, onMatchWordsChange,
            label = { Text("直达说法（多个用逗号分开，可空）") },
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp))
        OutlinedTextField(description, onDescriptionChange,
            label = { Text("一句话说明（给模型看，可空）") },
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp))

        val lineCount = if (code.isEmpty()) 0
            else code.count { it == '\n' } + 1
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("插件代码", color = Ink,
                fontSize = 14.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f), maxLines = 1,
                overflow = TextOverflow.Ellipsis)
            Text(if (codeExpanded) "收起代码" else "展开代码",
                color = Accent, fontSize = 14.sp, maxLines = 1,
                softWrap = false,
                modifier = Modifier.clickable {
                    onCodeExpandedChange(!codeExpanded)
                }.padding(horizontal = 6.dp, vertical = 8.dp))
        }
        if (codeExpanded) {
            // 展开也限高：代码框自己滚动，不再把保存按钮顶到天边
            OutlinedTextField(code, onCodeChange,
                label = { Text("JS 代码") },
                modifier = Modifier.fillMaxWidth()
                    .heightIn(min = 180.dp, max = 320.dp),
                shape = RoundedCornerShape(16.dp),
                textStyle = androidx.compose.ui.text.TextStyle(
                    fontFamily = FontFamily.Monospace, fontSize = 13.sp))
        } else {
            Column(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0xFFF2F7FC))
                    .clickable { onCodeExpandedChange(true) }
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    if (code.isBlank()) "代码是空的，点这里展开粘贴"
                    else "代码已折叠 · " + lineCount + " 行 · " +
                        code.length + " 字，点这里展开查看/修改",
                    color = Ink, fontSize = 13.sp,
                    fontWeight = FontWeight.Bold)
                if (code.isNotBlank()) {
                    Text(code.lineSequence().take(3)
                        .joinToString("\n"),
                        color = SubInk, fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}
