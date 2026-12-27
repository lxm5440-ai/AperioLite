package com.xlm.aperiolite.ui

import com.xlm.aperiolite.core.AppLog

import android.os.Bundle
import android.os.Build
import android.os.Environment
import android.content.ContentValues
import android.provider.MediaStore
import java.io.File
import androidx.activity.ComponentActivity
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.compose.BackHandler
import androidx.activity.result.contract.ActivityResultContracts
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.foundation.background
import androidx.compose.foundation.Image
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.animation.core.*
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import kotlin.math.roundToInt
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.painterResource
import com.xlm.aperiolite.R
import com.xlm.aperiolite.tools.TerminalEngine
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.viewinterop.AndroidView
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.browser.customtabs.CustomTabsIntent
import com.xlm.aperiolite.core.*
import com.xlm.aperiolite.data.*
import com.xlm.aperiolite.tools.*
import com.xlm.aperiolite.backup.GithubBackup
import com.xlm.aperiolite.backup.LocalBackup
import com.xlm.aperiolite.local.*
import com.xlm.aperiolite.voice.CallBargeIn
import com.xlm.aperiolite.voice.CallKeepAliveService
import com.xlm.aperiolite.voice.EchoFilter
import com.xlm.aperiolite.voice.SpokenTape
import com.xlm.aperiolite.voice.HeardText
import com.xlm.aperiolite.voice.InAppRecognizer
import com.xlm.aperiolite.voice.CustomVoiceClient
import com.xlm.aperiolite.voice.CustomVoiceNotice
import com.xlm.aperiolite.voice.SentenceSpeaker
import com.xlm.aperiolite.voice.VoiceInput
import com.xlm.aperiolite.voice.WakeService
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

// 外观设置分区独立文件，仍由 AppState 提供原有状态与回调。
@Composable
internal fun MainActivity.buildSettingsAppearance(s: MainActivity.AppState): @Composable ColumnScope.() -> Unit {
    with(s) {
        return {
                        if (settingsSection == "appearance") {
                        SectionCard("外观", "",
                            listOf(Color.White.copy(alpha = 0.92f), Color(0xFFFFF0C9))) {
                        // 光点默认与应用主题共用，也支持独立覆盖配色。
                        var dotUseAppTheme by remember {
                            mutableStateOf(store.dotUseAppTheme)
                        }
                        var dotTint by remember {
                            mutableStateOf(store.dotTint)
                        }
                        var dotCustomColor by remember {
                            mutableStateOf(store.dotCustomColor)
                        }
                        var dotAccentColor by remember {
                            mutableStateOf(store.dotAccentColor)
                        }
                        var dotSize by remember {
                            mutableFloatStateOf(store.dotSize.toFloat())
                        }
                        var dotOpacity by remember {
                            mutableFloatStateOf(store.dotOpacity)
                        }
                        var dotStyle by remember {
                            mutableStateOf(store.dotStyle)
                        }
                        var dotImageShape by remember {
                            mutableStateOf(store.dotImageShape)
                        }
                        var dotImageRing by remember {
                            mutableStateOf(store.dotImageRing)
                        }
                        var bubbleStyle by remember {
                            mutableStateOf(store.bubbleStyle)
                        }
                        var bubbleOpacity by remember {
                            mutableStateOf(store.bubbleOpacity)
                        }
                        var userBubbleColor by remember {
                            mutableStateOf(store.userBubbleColor)
                        }
                        var aiBubbleColor by remember {
                            mutableStateOf(store.aiBubbleColor)
                        }
                        var bubbleTextMode by remember {
                            mutableStateOf(store.bubbleTextMode)
                        }
                        var bubbleTextColor by remember {
                            mutableStateOf(store.bubbleTextColor)
                        }
                        var bubbleBorderEnabled by remember {
                            mutableStateOf(store.bubbleBorderEnabled)
                        }
                        var blurTarget by remember { mutableStateOf("chat") }
                        val customOrbBmp = remember(appearanceTick) {
                            appearanceBitmap("orb")
                        }
                        var dotGlow by remember { mutableFloatStateOf(store.dotGlow) }
                        var dotMotion by remember { mutableFloatStateOf(store.dotMotion) }
                        var dotCoreScale by remember { mutableFloatStateOf(store.dotCoreScale) }
                        val orbSliderColors = SliderDefaults.colors(
                            thumbColor = Accent,
                            activeTrackColor = Accent,
                            inactiveTrackColor = Accent.copy(alpha = 0.22f)
                        )
                        val previewTintInt = remember(dotUseAppTheme, theme, dotTint, dotCustomColor) {
                            val key = if (dotUseAppTheme) theme else dotTint
                            if (key == "custom") {
                                runCatching { android.graphics.Color.parseColor(dotCustomColor) }
                                    .getOrDefault(android.graphics.Color.rgb(64, 160, 255))
                            } else when (key) {
                                "cream", "amber" -> android.graphics.Color.rgb(230, 160, 65)
                                "mint" -> android.graphics.Color.rgb(54, 184, 145)
                                "pink", "rose" -> android.graphics.Color.rgb(235, 105, 157)
                                "violet" -> android.graphics.Color.rgb(150, 116, 235)
                                "ice" -> android.graphics.Color.rgb(125, 220, 245)
                                "indigo" -> android.graphics.Color.rgb(92, 104, 220)
                                "coral" -> android.graphics.Color.rgb(255, 125, 105)
                                "lime" -> android.graphics.Color.rgb(165, 210, 85)
                                "white" -> android.graphics.Color.rgb(235, 242, 255)
                                else -> android.graphics.Color.rgb(64, 160, 255)
                            }
                        }
                        val previewAccentInt = remember(dotAccentColor) {
                            runCatching { android.graphics.Color.parseColor(dotAccentColor) }
                                .getOrDefault(android.graphics.Color.rgb(184, 230, 255))
                        }
                        var appearanceTab by remember { mutableStateOf("theme") }
                        var presetNameInput by remember { mutableStateOf("") }
                        var presetTick by remember { mutableIntStateOf(0) }
                        val savedPresets = remember(presetTick) { store.listAppearancePresets() }

                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            listOf(
                                "theme" to "主题气泡",
                                "bg" to "背景头像",
                                "orb" to "悬浮光点",
                                "presets" to "我的预设"
                            ).forEach { (tid, tlabel) ->
                                val active = appearanceTab == tid
                                Box(
                                    Modifier.weight(1f)
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(if (active) Accent else Color.White.copy(alpha = 0.9f))
                                        .border(
                                            0.8.dp,
                                            if (active) Accent else SettingsVisuals.borderColor,
                                            RoundedCornerShape(999.dp)
                                        )
                                        .clickable { appearanceTab = tid }
                                        .padding(vertical = 8.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        tlabel,
                                        color = if (active) Color.White else Ink,
                                        fontSize = 12.sp,
                                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            }
                        }

                        if (appearanceTab == "theme") {
                        Text("主题色", color = SubInk, fontSize = 13.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("sky" to "浅蓝", "cream" to "奶油",
                                "mint" to "薄荷", "pink" to "粉").forEach { (id, label) ->
                                Box(
                                    Modifier.weight(1f).clip(RoundedCornerShape(999.dp))
                                        .background(if (theme == id) Accent
                                            else Color.White.copy(alpha = 0.85f))
                                        .clickable {
                                            theme = id; store.theme = id
                                            if (store.dotUseAppTheme)
                                                FloatingDotService.refreshAppearance(
                                                    this@buildSettingsAppearance)
                                        }
                                        .padding(vertical = 9.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(label, fontSize = 13.sp,
                                        maxLines = 1, softWrap = false,
                                        overflow = TextOverflow.Ellipsis,
                                        color = if (theme == id) Color.White else Ink)
                                }
                            }
                        }
                        // ================= 对话气泡样式与透明度 =================
                        Column(
                            Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .background(Color.White.copy(alpha = 0.85f))
                                .border(1.dp, SettingsVisuals.borderColor, RoundedCornerShape(16.dp))
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text("对话气泡与透明", color = Ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                            Text("调低透明度可透出背景图；切换无框或毛玻璃风格不遮挡画面", color = SubInk, fontSize = 11.sp)
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                            ) {
                                listOf(
                                    "rounded" to "经典圆角",
                                    "capsule" to "灵动胶囊",
                                    "glass" to "毛玻璃",
                                    "outline" to "极简描边",
                                    "minimal" to "无框悬浮"
                                ).forEach { (bid, blabel) ->
                                    val sel = bubbleStyle == bid
                                    Box(
                                        Modifier.clip(RoundedCornerShape(999.dp))
                                            .background(if (sel) Accent else Color(0xFFF2F5FA))
                                            .clickable {
                                                bubbleStyle = bid
                                                store.bubbleStyle = bid
                                                appearanceTick++
                                            }
                                            .padding(horizontal = 12.dp, vertical = 7.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(blabel, color = if (sel) Color.White else Ink, fontSize = 12.sp, maxLines = 1)
                                    }
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf(0f to "全透明", 0.38f to "轻透", 0.65f to "毛玻璃", 0.92f to "实色").forEach { (ov, olabel) ->
                                    val sel = kotlin.math.abs(bubbleOpacity - ov) < 0.08f
                                    Box(
                                        Modifier.weight(1f)
                                            .clip(RoundedCornerShape(999.dp))
                                            .background(if (sel) Accent else Color(0xFFF2F5FA))
                                            .clickable {
                                                bubbleOpacity = ov
                                                store.bubbleOpacity = ov
                                                appearanceTick++
                                            }
                                            .padding(vertical = 6.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(olabel, color = if (sel) Color.White else Ink, fontSize = 11.sp, maxLines = 1)
                                    }
                                }
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("透明度", color = Ink, fontSize = 13.sp, modifier = Modifier.widthIn(min = 52.dp))
                                Slider(
                                    value = bubbleOpacity,
                                    onValueChange = {
                                        bubbleOpacity = it
                                        store.bubbleOpacity = it
                                        appearanceTick++
                                    },
                                    valueRange = 0f..1f,
                                    colors = orbSliderColors,
                                    modifier = Modifier.weight(1f)
                                )
                                Text("${(bubbleOpacity * 100).roundToInt()}%", color = SubInk, fontSize = 12.sp,
                                    modifier = Modifier.widthIn(min = 38.dp), textAlign = TextAlign.End)
                            }
                            ColorSpectrumPicker(
                                title = "我的气泡颜色",
                                hexColor = userBubbleColor,
                                accentColor = Accent,
                                inkColor = Ink,
                                subInkColor = SubInk,
                                onColorSelected = { hex ->
                                    userBubbleColor = hex
                                    store.userBubbleColor = hex
                                    appearanceTick++
                                }
                            )
                            ColorSpectrumPicker(
                                title = "AI 气泡颜色",
                                hexColor = aiBubbleColor,
                                accentColor = Accent,
                                inkColor = Ink,
                                subInkColor = SubInk,
                                onColorSelected = { hex ->
                                    aiBubbleColor = hex
                                    store.aiBubbleColor = hex
                                    appearanceTick++
                                }
                            )
                            Text("文字颜色", color = Ink, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf(
                                    "auto" to "自动",
                                    "light" to "白字",
                                    "dark" to "黑字",
                                    "custom" to "自选色"
                                ).forEach { (mid, mlabel) ->
                                    val sel = bubbleTextMode == mid
                                    Box(
                                        Modifier.weight(1f)
                                            .clip(RoundedCornerShape(999.dp))
                                            .background(if (sel) Accent else Color(0xFFF2F5FA))
                                            .clickable {
                                                bubbleTextMode = mid
                                                store.bubbleTextMode = mid
                                                appearanceTick++
                                            }
                                            .padding(vertical = 7.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(mlabel, color = if (sel) Color.White else Ink, fontSize = 12.sp, maxLines = 1)
                                    }
                                }
                            }
                            if (bubbleTextMode == "custom") {
                                ColorSpectrumPicker(
                                    title = "自定义文字颜色",
                                    hexColor = bubbleTextColor,
                                    accentColor = Accent,
                                    inkColor = Ink,
                                    subInkColor = SubInk,
                                    onColorSelected = { hex ->
                                        bubbleTextColor = hex
                                        store.bubbleTextColor = hex
                                        appearanceTick++
                                    }
                                )
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("显示气泡边框", color = Ink, fontSize = 13.sp)
                                    Text("无框悬浮模式下自动隐藏边框", color = SubInk, fontSize = 11.sp)
                                }
                                CompactSwitch(checked = bubbleBorderEnabled, onCheckedChange = {
                                    bubbleBorderEnabled = it
                                    store.bubbleBorderEnabled = it
                                    appearanceTick++
                                })
                            }
                        }
                        }

                        if (appearanceTab == "bg") {
                        Text("背景图片", color = SubInk, fontSize = 13.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("unified" to "统一背景",
                                "separate" to "分别设置").forEach { (id, label) ->
                                Box(
                                    Modifier.weight(1f).clip(RoundedCornerShape(999.dp))
                                        .background(if (wallpaperMode == id) Accent
                                            else Color.White.copy(alpha = 0.85f))
                                        .clickable {
                                            wallpaperMode = id
                                            store.wallpaperMode = id
                                        }.padding(vertical = 9.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(label, fontSize = 13.sp,
                                        maxLines = 1, softWrap = false,
                                        overflow = TextOverflow.Ellipsis,
                                        color = if (wallpaperMode == id)
                                            Color.White else Ink)
                                }
                            }
                        }
                        val wallpaperRows = if (wallpaperMode == "unified")
                            listOf("all" to "全部界面")
                        else listOf("chat" to "对话页", "sidebar" to "侧边栏",
                            "settings" to "设置页")
                        wallpaperRows.forEach { (target, label) ->
                            AppearanceImageRow(label, appearanceBitmap(target),
                                avatar = false,
                                onPick = { pickAppearance(target) },
                                onClear = {
                                    store.clearAppearanceImage(target)
                                    appearanceTick++; notice = "已恢复默认背景"
                                })
                        }
                        AppearanceImageRow("AI 头像", appearanceBitmap("avatar"),
                            avatar = true,
                            onPick = { pickAppearance("avatar") },
                            onClear = {
                                store.clearAppearanceImage("avatar")
                                appearanceTick++; notice = "已恢复默认头像"
                            })
                        AppearanceImageRow("我的头像", appearanceBitmap("userAvatar"),
                            avatar = true,
                            onPick = { pickAppearance("userAvatar") },
                            onClear = {
                                store.clearAppearanceImage("userAvatar")
                                appearanceTick++; notice = "已恢复默认头像"
                            })
                        if (wallpaperMode == "separate") {
                            Text("分别调整各界面模糊与暗度", color = SubInk, fontSize = 12.sp)
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf("chat" to "对话页", "sidebar" to "侧边栏", "settings" to "设置页").forEach { (tid, tlabel) ->
                                    val sel = blurTarget == tid
                                    Box(
                                        Modifier.weight(1f)
                                            .clip(RoundedCornerShape(999.dp))
                                            .background(if (sel) Accent else Color.White.copy(alpha = 0.85f))
                                            .clickable { blurTarget = tid }
                                            .padding(vertical = 7.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(tlabel, color = if (sel) Color.White else Ink, fontSize = 12.sp, maxLines = 1)
                                    }
                                }
                            }
                        }
                        val shownBlur = if (wallpaperMode == "separate") store.wallpaperBlurFor(blurTarget) else wallpaperBlur
                        val shownDim = if (wallpaperMode == "separate") store.wallpaperDimFor(blurTarget) else wallpaperDim
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("模糊", color = Ink, fontSize = 14.sp,
                                maxLines = 1, softWrap = false, modifier = Modifier.widthIn(min = 48.dp))
                            Slider(value = shownBlur,
                                onValueChange = {
                                    if (wallpaperMode == "separate") {
                                        store.setWallpaperBlurFor(blurTarget, it)
                                        appearanceTick++
                                    } else {
                                        wallpaperBlur = it; store.wallpaperBlur = it
                                    }
                                },
                                valueRange = 0f..24f,
                                colors = orbSliderColors,
                                modifier = Modifier.weight(1f))
                            Text(shownBlur.toInt().toString(),
                                color = SubInk, fontSize = 13.sp,
                                maxLines = 1, softWrap = false, modifier = Modifier.widthIn(min = 28.dp),
                                textAlign = TextAlign.End)
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("暗度", color = Ink, fontSize = 14.sp,
                                maxLines = 1, softWrap = false, modifier = Modifier.widthIn(min = 48.dp))
                            Slider(value = shownDim,
                                onValueChange = {
                                    if (wallpaperMode == "separate") {
                                        store.setWallpaperDimFor(blurTarget, it)
                                        appearanceTick++
                                    } else {
                                        wallpaperDim = it; store.wallpaperDim = it
                                    }
                                },
                                valueRange = 0f..0.65f,
                                colors = orbSliderColors,
                                modifier = Modifier.weight(1f))
                            Text((shownDim * 100).toInt().toString() + "%",
                                color = SubInk, fontSize = 13.sp,
                                maxLines = 1, softWrap = false, modifier = Modifier.widthIn(min = 40.dp),
                                textAlign = TextAlign.End)
                        }
                        OutlinedButton(onClick = {
                            store.clearAllAppearanceImages()
                            wallpaperBlur = 0f; store.wallpaperBlur = 0f
                            wallpaperDim = 0.12f; store.wallpaperDim = 0.12f
                            appearanceTick++; notice = "外观已恢复默认"
                        }, shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
                            Text("恢复默认外观", color = Ink)
                        }

                        }

                        if (appearanceTab == "orb") {
                        var showAdvancedOrb by remember { mutableStateOf(false) }
                        val showOrbEffects = dotStyle != "image" || dotImageRing
                        val cardDivider = Color(0xFFE6ECF4)
                        SectionCard("悬浮光点", "实时预览形态、颜色与光效") {
                            Box(
                                Modifier.fillMaxWidth()
                                    .height(124.dp)
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(Color(0xFF101828))
                                    .border(1.dp, Color(0xFF26334D), RoundedCornerShape(16.dp)),
                                contentAlignment = Alignment.Center
                            ) {
                                val previewPx = dotSize.roundToInt().coerceIn(40, 100)
                                AndroidView(
                                    factory = { ctx -> GlassOrbView(ctx) },
                                    update = { orb ->
                                        orb.edgeMode = false
                                        orb.style = dotStyle
                                        orb.tintColor = previewTintInt
                                        orb.accentColor = previewAccentInt
                                        orb.opacity = dotOpacity
                                        orb.glowStrength = dotGlow
                                        orb.motionSpeed = dotMotion
                                        orb.coreScale = dotCoreScale
                                        orb.customImage = customOrbBmp
                                        orb.imageShape = dotImageShape
                                        orb.imageRing = dotImageRing
                                        orb.invalidate()
                                    },
                                    modifier = Modifier.size(previewPx.dp)
                                )
                                Text(
                                    "${dotSize.roundToInt()}dp · ${(dotOpacity * 100).roundToInt()}%",
                                    color = Color.White.copy(alpha = 0.68f),
                                    fontSize = 11.sp,
                                    modifier = Modifier.align(Alignment.BottomCenter)
                                        .padding(bottom = 7.dp)
                                )
                            }
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.fillMaxWidth()
                                    .horizontalScroll(rememberScrollState())
                            ) {
                                OrbAppearancePresets.ALL.forEach { preset ->
                                    val swatchColor = remember(preset.tintHex) {
                                        Color(android.graphics.Color.parseColor(preset.tintHex))
                                    }
                                    val active = !dotUseAppTheme && dotTint == "custom" &&
                                        dotCustomColor.equals(preset.tintHex, ignoreCase = true)
                                    Row(
                                        Modifier.clip(RoundedCornerShape(999.dp))
                                            .background(if (active) Accent else Color.White.copy(alpha = 0.9f))
                                            .border(0.8.dp, if (active) Accent else SettingsVisuals.borderColor, RoundedCornerShape(999.dp))
                                            .clickable {
                                                dotUseAppTheme = false
                                                dotTint = "custom"
                                                dotCustomColor = preset.tintHex
                                                dotAccentColor = preset.accentHex
                                                dotGlow = preset.glow
                                                dotMotion = preset.motion
                                                dotCoreScale = preset.coreScale
                                                store.dotUseAppTheme = false
                                                store.dotTint = "custom"
                                                store.dotCustomColor = preset.tintHex
                                                store.dotAccentColor = preset.accentHex
                                                store.dotGlow = preset.glow
                                                store.dotMotion = preset.motion
                                                store.dotCoreScale = preset.coreScale
                                                FloatingDotService.refreshAppearance(this@buildSettingsAppearance)
                                            }
                                            .padding(horizontal = 10.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                                    ) {
                                        Box(
                                            Modifier.size(11.dp)
                                                .clip(CircleShape)
                                                .background(swatchColor)
                                                .border(0.8.dp, Color.White.copy(alpha = 0.7f), CircleShape)
                                        )
                                        Text(
                                            preset.label,
                                            color = if (active) Color.White else Ink,
                                            fontSize = 11.sp,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                    }
                                }
                            }
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                listOf("halo" to "星环",
                                    "spark" to "星芒",
                                    "core" to "流光",
                                    "image" to "自定义图").forEach { (id, label) ->
                                    Box(Modifier.weight(1f)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(if (dotStyle == id) Accent
                                            else Color.White.copy(alpha = 0.9f))
                                        .border(0.8.dp, if (dotStyle == id) Accent
                                            else Color(0xFFE4EAF2), RoundedCornerShape(12.dp))
                                        .clickable {
                                            dotStyle = id
                                            store.dotStyle = id
                                            FloatingDotService.refreshAppearance(
                                                this@buildSettingsAppearance)
                                        }.padding(vertical = 9.dp),
                                        contentAlignment = Alignment.Center) {
                                        Column(
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            FloatingDotStyleGlyph(
                                                id, selected = dotStyle == id
                                            )
                                            Text(label, color = if (dotStyle == id)
                                                Color.White else Ink, fontSize = 11.sp,
                                                maxLines = 1, softWrap = false)
                                        }
                                    }
                                }
                            }
                            if (dotStyle == "image") {
                                Column(
                                    Modifier.fillMaxWidth()
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(Color(0xFFF5F7FB))
                                        .padding(horizontal = 10.dp, vertical = 9.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        OutlinedButton(
                                            onClick = { pickAppearance("orb") },
                                            modifier = Modifier.weight(1f).heightIn(min = 38.dp),
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                        ) {
                                            Text(
                                                if (customOrbBmp == null) "选择图片" else "更换图片",
                                                color = Accent,
                                                fontSize = 12.sp
                                            )
                                        }
                                        if (customOrbBmp != null) {
                                            OutlinedButton(
                                                onClick = {
                                                    store.clearAppearanceImage("orb")
                                                    appearanceTick++
                                                    FloatingDotService.refreshAppearance(this@buildSettingsAppearance)
                                                    notice = "已清除自定义光点图片"
                                                },
                                                modifier = Modifier.heightIn(min = 38.dp),
                                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                                            ) {
                                                Text("清除", color = Coral, fontSize = 12.sp)
                                            }
                                        }
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        (listOf("circle" to "圆形", "squircle" to "圆角", "square" to "方形") +
                                            if (customOrbBmp?.hasAlpha() == true || dotImageShape == "silhouette")
                                                listOf("silhouette" to "人物轮廓") else emptyList()).forEach { (sid, slabel) ->
                                            val sel = dotImageShape == sid
                                            Box(
                                                Modifier.weight(1f)
                                                    .clip(RoundedCornerShape(999.dp))
                                                    .background(if (sel) Accent else Color.White)
                                                    .border(0.8.dp, if (sel) Accent else SettingsVisuals.borderColor, RoundedCornerShape(999.dp))
                                                    .clickable {
                                                        dotImageShape = sid
                                                        store.dotImageShape = sid
                                                        FloatingDotService.refreshAppearance(this@buildSettingsAppearance)
                                                    }
                                                    .padding(vertical = 6.dp),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Text(slabel, color = if (sel) Color.White else Ink, fontSize = 11.sp)
                                            }
                                        }
                                    }
                                    if (dotImageShape == "silhouette") {
                                        Text("当前使用透明人物轮廓；重新选择普通图片后可再次提取。",
                                            color = SubInk, fontSize = 11.sp)
                                    }
                                    HorizontalDivider(thickness = 0.6.dp, color = cardDivider)
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f)) {
                                            Text("外圈光环", color = Ink, fontSize = 13.sp)
                                            Text("关闭后只显示纯净图案", color = SubInk, fontSize = 10.sp)
                                        }
                                        CompactSwitch(checked = dotImageRing, onCheckedChange = {
                                            dotImageRing = it
                                            store.dotImageRing = it
                                            FloatingDotService.refreshAppearance(this@buildSettingsAppearance)
                                        })
                                    }
                                }
                            }
                            if (showOrbEffects) {
                                Column(
                                    Modifier.fillMaxWidth()
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(Color(0xFFF5F7FB))
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f)) {
                                            Text("跟随应用主题", color = Ink, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                                            Text("主题色变化时自动同步到光点", color = SubInk, fontSize = 10.sp)
                                        }
                                        CompactSwitch(
                                            checked = dotUseAppTheme,
                                            onCheckedChange = {
                                                dotUseAppTheme = it
                                                store.dotUseAppTheme = it
                                                FloatingDotService.refreshAppearance(this@buildSettingsAppearance)
                                            }
                                        )
                                    }
                                    if (!dotUseAppTheme) {
                                        Row(
                                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                                            modifier = Modifier.fillMaxWidth()
                                                .horizontalScroll(rememberScrollState())
                                        ) {
                                            listOf("sky" to "蓝", "violet" to "紫",
                                                "mint" to "绿", "rose" to "粉",
                                                "amber" to "金", "ice" to "冰",
                                                "indigo" to "靛", "coral" to "珊瑚",
                                                "lime" to "青柠", "white" to "银白").forEach { (id, label) ->
                                                Box(Modifier.clip(RoundedCornerShape(999.dp))
                                                    .background(if (dotTint == id) Accent else Color.White)
                                                    .border(0.6.dp, if (dotTint == id) Accent else cardDivider, RoundedCornerShape(999.dp))
                                                    .clickable {
                                                        dotTint = id
                                                        store.dotTint = id
                                                        FloatingDotService.refreshAppearance(this@buildSettingsAppearance)
                                                    }.padding(horizontal = 10.dp, vertical = 5.dp),
                                                    contentAlignment = Alignment.Center) {
                                                    Text(label, color = if (dotTint == id) Color.White else Ink, fontSize = 11.sp)
                                                }
                                            }
                                        }
                                    }
                                    HorizontalDivider(thickness = 0.6.dp, color = cardDivider)
                                    ColorSpectrumPicker(
                                        title = "光点主色",
                                        hexColor = dotCustomColor,
                                        accentColor = Accent,
                                        inkColor = Ink,
                                        subInkColor = SubInk,
                                        onColorSelected = { hex ->
                                            dotCustomColor = hex
                                            dotTint = "custom"
                                            dotUseAppTheme = false
                                            store.dotCustomColor = hex
                                            store.dotTint = "custom"
                                            store.dotUseAppTheme = false
                                            FloatingDotService.refreshAppearance(this@buildSettingsAppearance)
                                        }
                                    )
                                    HorizontalDivider(thickness = 0.6.dp, color = cardDivider)
                                    ColorSpectrumPicker(
                                        title = "渐变高光",
                                        hexColor = dotAccentColor,
                                        accentColor = Accent,
                                        inkColor = Ink,
                                        subInkColor = SubInk,
                                        onColorSelected = { hex ->
                                            dotAccentColor = hex
                                            store.dotAccentColor = hex
                                            FloatingDotService.refreshAppearance(this@buildSettingsAppearance)
                                        }
                                    )
                                }
                            }
                            Column(
                                Modifier.fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(Color(0xFFF5F7FB))
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("大小", color = Ink, fontSize = 13.sp, modifier = Modifier.width(34.dp))
                                    Slider(
                                        value = dotSize,
                                        onValueChange = {
                                            dotSize = it
                                            store.dotSize = it.roundToInt()
                                            FloatingDotService.refreshAppearance(this@buildSettingsAppearance)
                                        },
                                        valueRange = 40f..112f,
                                        colors = orbSliderColors,
                                        modifier = Modifier.weight(1f).height(34.dp)
                                    )
                                    Text(
                                        "${dotSize.roundToInt()}dp",
                                        color = SubInk,
                                        fontSize = 11.sp,
                                        modifier = Modifier.width(38.dp),
                                        textAlign = TextAlign.End
                                    )
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("透明", color = Ink, fontSize = 13.sp, modifier = Modifier.width(34.dp))
                                    Slider(
                                        value = dotOpacity,
                                        onValueChange = {
                                            dotOpacity = it
                                            store.dotOpacity = it
                                            FloatingDotService.refreshAppearance(this@buildSettingsAppearance)
                                        },
                                        valueRange = 0.55f..1f,
                                        colors = orbSliderColors,
                                        modifier = Modifier.weight(1f).height(34.dp)
                                    )
                                    Text(
                                        "${(dotOpacity * 100).roundToInt()}%",
                                        color = SubInk,
                                        fontSize = 11.sp,
                                        modifier = Modifier.width(38.dp),
                                        textAlign = TextAlign.End
                                    )
                                }
                            }
                            if (showOrbEffects) {
                                Column(
                                    Modifier.fillMaxWidth()
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(Color(0xFFF5F7FB))
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Row(
                                        Modifier.fillMaxWidth()
                                            .clickable { showAdvancedOrb = !showAdvancedOrb },
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            "高级光效",
                                            color = Ink,
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.Medium
                                        )
                                        Spacer(Modifier.width(8.dp))
                                        Text(
                                            "光晕 ${(dotGlow * 100).roundToInt()}% · 速度 ${(dotMotion * 100).roundToInt()}%",
                                            color = SubInk,
                                            fontSize = 10.sp,
                                            modifier = Modifier.weight(1f),
                                            maxLines = 1
                                        )
                                        Text(
                                            if (showAdvancedOrb) "收起 ▴" else "展开 ▾",
                                            color = Accent,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                    }
                                    AnimatedVisibility(
                                        visible = showAdvancedOrb,
                                        enter = expandVertically() + fadeIn(),
                                        exit = shrinkVertically() + fadeOut()
                                    ) {
                                        Column(
                                            Modifier.fillMaxWidth().padding(top = 4.dp),
                                            verticalArrangement = Arrangement.spacedBy(2.dp)
                                        ) {
                                            HorizontalDivider(thickness = 0.6.dp, color = cardDivider)
                                            Spacer(Modifier.height(2.dp))
                                            listOf(
                                                Triple("光晕强度", dotGlow, 0f..1f),
                                                Triple("动画速度", dotMotion, 0f..2f),
                                                Triple("核心大小", dotCoreScale, 0.65f..1.35f)
                                            ).forEach { (label, value, range) ->
                                                Row(verticalAlignment = Alignment.CenterVertically) {
                                                    Text(label, color = Ink, fontSize = 12.sp, modifier = Modifier.width(58.dp))
                                                    Slider(
                                                        value = value,
                                                        onValueChange = { next ->
                                                            when (label) {
                                                                "光晕强度" -> { dotGlow = next; store.dotGlow = next }
                                                                "动画速度" -> { dotMotion = next; store.dotMotion = next }
                                                                else -> { dotCoreScale = next; store.dotCoreScale = next }
                                                            }
                                                            FloatingDotService.refreshAppearance(this@buildSettingsAppearance)
                                                        },
                                                        valueRange = range,
                                                        colors = orbSliderColors,
                                                        modifier = Modifier.weight(1f).height(32.dp)
                                                    )
                                                    Text(
                                                        "${(value * 100).roundToInt()}%",
                                                        color = SubInk,
                                                        fontSize = 11.sp,
                                                        modifier = Modifier.width(38.dp),
                                                        textAlign = TextAlign.End
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            TextButton(
                                onClick = {
                                    dotUseAppTheme = true
                                    dotTint = "sky"
                                    dotSize = 68f
                                    dotOpacity = 0.94f
                                    dotStyle = "halo"
                                    dotGlow = 0.72f
                                    dotMotion = 1f
                                    dotCoreScale = 1f
                                    dotAccentColor = "#B8E6FF"
                                    store.dotAccentColor = "#B8E6FF"
                                    store.dotGlow = 0.72f
                                    store.dotMotion = 1f
                                    store.dotCoreScale = 1f
                                    store.dotUseAppTheme = true
                                    store.dotTint = "sky"
                                    store.dotSize = 68
                                    store.dotOpacity = 0.94f
                                    store.dotStyle = "halo"
                                    FloatingDotService.refreshAppearance(this@buildSettingsAppearance)
                                },
                                modifier = Modifier.fillMaxWidth().height(36.dp),
                                contentPadding = PaddingValues(vertical = 4.dp)
                            ) {
                                Text("恢复光点默认", color = SubInk, fontSize = 12.sp)
                            }
                        }
                        }

                        if (appearanceTab == "presets") {
                            Column(
                                Modifier.fillMaxWidth()
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(Color.White.copy(alpha = 0.88f))
                                    .border(1.dp, SettingsVisuals.borderColor, RoundedCornerShape(16.dp))
                                    .padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Text("保存当前整套外观", color = Ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                                Text("将当前的主题色、气泡风格与透明度、光点形态与颜色、背景模糊暗度保存为一套方案，随时一键切换。", color = SubInk, fontSize = 11.sp)
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    BasicTextField(
                                        value = presetNameInput,
                                        onValueChange = { presetNameInput = it.take(24) },
                                        singleLine = true,
                                        textStyle = TextStyle(color = Ink, fontSize = 14.sp),
                                        cursorBrush = SolidColor(Accent),
                                        modifier = Modifier.weight(1f)
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(Color(0xFFF2F5FA))
                                            .padding(horizontal = 10.dp, vertical = 9.dp)
                                    )
                                    OutlinedButton(onClick = {
                                        val nm = presetNameInput.trim()
                                        if (nm.isEmpty()) {
                                            notice = "先输入一个预设名字"
                                        } else if (store.saveAppearancePreset(nm)) {
                                            presetNameInput = ""
                                            presetTick++
                                            notice = "已保存预设「$nm」"
                                        } else {
                                            notice = "保存失败，请重试"
                                        }
                                    }) { Text("保存", color = Accent, fontSize = 12.sp) }
                                }
                                if (savedPresets.isEmpty()) {
                                    Text("还没有保存过自定义预设", color = SubInk, fontSize = 12.sp)
                                } else {
                                    savedPresets.forEach { p ->
                                        Row(
                                            Modifier.fillMaxWidth()
                                                .clip(RoundedCornerShape(12.dp))
                                                .background(Color(0xFFF5F7FB))
                                                .padding(horizontal = 10.dp, vertical = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            Column(Modifier.weight(1f)) {
                                                Text(p.name, color = Ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                                Text(p.summary, color = SubInk, fontSize = 10.sp)
                                            }
                                            Text(
                                                "应用",
                                                color = Accent,
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(999.dp))
                                                    .background(Accent.copy(alpha = 0.12f))
                                                    .clickable {
                                                        if (store.applyAppearancePreset(p.name)) {
                                                            theme = store.theme
                                                            dotUseAppTheme = store.dotUseAppTheme
                                                            dotTint = store.dotTint
                                                            dotCustomColor = store.dotCustomColor
                                                            dotAccentColor = store.dotAccentColor
                                                            dotSize = store.dotSize.toFloat()
                                                            dotOpacity = store.dotOpacity
                                                            dotStyle = store.dotStyle
                                                            dotImageShape = store.dotImageShape
                                                            dotImageRing = store.dotImageRing
                                                            bubbleStyle = store.bubbleStyle
                                                            bubbleOpacity = store.bubbleOpacity
                                                            userBubbleColor = store.userBubbleColor
                                                            aiBubbleColor = store.aiBubbleColor
                                                            bubbleTextMode = store.bubbleTextMode
                                                            bubbleTextColor = store.bubbleTextColor
                                                            bubbleBorderEnabled = store.bubbleBorderEnabled
                                                            wallpaperMode = store.wallpaperMode
                                                            wallpaperBlur = store.wallpaperBlur
                                                            wallpaperDim = store.wallpaperDim
                                                            appearanceTick++
                                                            FloatingDotService.refreshAppearance(this@buildSettingsAppearance)
                                                            notice = "已切换预设「${p.name}」"
                                                        }
                                                    }
                                                    .padding(horizontal = 10.dp, vertical = 5.dp)
                                            )
                                            Text(
                                                "删除",
                                                color = Coral,
                                                fontSize = 12.sp,
                                                modifier = Modifier
                                                    .clickable {
                                                        if (store.deleteAppearancePreset(p.name)) {
                                                            presetTick++
                                                            notice = "已删除预设「${p.name}」"
                                                        }
                                                    }
                                                    .padding(horizontal = 6.dp, vertical = 5.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        }
                        }
        }
    }
}
