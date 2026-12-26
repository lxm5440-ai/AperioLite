package com.xlm.aperiolite.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xlm.aperiolite.data.ModelCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import kotlin.math.sqrt

// 从 MainActivity.kt 尾部拆出（2026-12-17 大文件拆分）：不引用
// Activity 成员/状态的纯 UI 组件，改 internal 顶层函数，调用处不改名。
// DeviceCard/SectionCard 2026-12-23 已拆到 MainCardsExports.kt
// （展开状态改 LocalContext.current 读同一 "lite" 偏好）。

// 固定形状/渐变只建一次（性能攒批）：以前每次重组都新建
// RoundedCornerShape/Brush，侧栏滑动、列表滚动时纯属白分配；
// 颜色/圆角数值与原来逐字一致，只改成复用同一实例。
private val PillShape = RoundedCornerShape(999.dp)
private val CardShape16 = RoundedCornerShape(16.dp)
private val CardShape12 = RoundedCornerShape(12.dp)
private val ThumbShape14 = RoundedCornerShape(14.dp)
private val DeviceSpaceBrush = Brush.linearGradient(
    listOf(Color(0xFFF8FAFC), Color(0xFFEEF2F6)))
private val AppearanceThumbBrush = Brush.linearGradient(
    listOf(Color(0xFFF1F4F9), Color(0xFFE9EEF5)))
private val WallpaperWhiteOverlay = Color.White.copy(alpha = 0.16f)
private val NavBadgeDefault = Triple("⚙", Color(0xFFF1F5F9), Color(0xFF475569))
private val NavBadgeStyles: Map<String, Triple<String, Color, Color>> = mapOf(
    "model" to Triple("✦", Color(0xFFE8F1FF), Color(0xFF2563EB)),
    "device" to Triple("▤", Color(0xFFE6F7F7), Color(0xFF0D9488)),
    "permissions" to Triple("⬡", Color(0xFFF1ECFF), Color(0xFF7C3AED)),
    "terminal" to Triple("⌘", Color(0xFFEEF2F7), Color(0xFF334155)),
    "scripts" to Triple("▦", Color(0xFFE7F8EE), Color(0xFF16A34A)),
    "widget" to Triple("☁", Color(0xFFE6F4FF), Color(0xFF0284C7)),
    "appaccess" to Triple("▣", Color(0xFFEEF0FF), Color(0xFF4F46E5)),
    "appearance" to Triple("◐", Color(0xFFFEF6E0), Color(0xFFD97706)),
    "general" to Triple("☰", Color(0xFFEBF3FF), Color(0xFF2563EB)),
    "memory" to Triple("✧", Color(0xFFF3EDFF), Color(0xFF7C3AED)),
    "account" to Triple("◉", Color(0xFFFCEBF2), Color(0xFFDB2777)),
    "backup" to Triple("⇪", Color(0xFFE7F8EE), Color(0xFF16A34A)),
    "log" to Triple("≡", Color(0xFFFFF4E5), Color(0xFFEA580C)),
    "about" to Triple("i", Color(0xFFF1F5F9), Color(0xFF475569)),
    "settings" to Triple("⚙", Color(0xFFEEF4FF), Color(0xFF2563EB))
)

/**
 * 设备空间图标：浅蓝玻璃圆里一台显示器 + 手机小窗 + 光轨弧线，
 * 与光轨台面同色系，手绘几何不用 emoji。
 */
@Composable
internal fun DeviceSpaceIcon(size: Dp = 52.dp) {
    Box(
        Modifier.size(size)
            .shadow(4.dp, CircleShape)
            .clip(CircleShape)
            .background(DeviceSpaceBrush)
            .border(1.5.dp, Color.White.copy(alpha = 0.95f), CircleShape),
        contentAlignment = Alignment.Center
    ) {
        Canvas(Modifier.size(size * 0.72f)) {
            val w = this.size.width; val h = this.size.height
            // 光轨弧线
            drawArc(
                color = Color.White.copy(alpha = 0.75f),
                startAngle = 200f, sweepAngle = 150f, useCenter = false,
                topLeft = Offset(w * 0.04f, h * 0.04f),
                size = Size(w * 0.92f, h * 0.92f),
                style = Stroke(width = w * 0.045f)
            )
            // 显示器
            drawRoundRect(
                color = Color.White,
                topLeft = Offset(w * 0.14f, h * 0.22f),
                size = Size(w * 0.58f, h * 0.42f),
                cornerRadius = CornerRadius(w * 0.07f, w * 0.07f)
            )
            drawRoundRect(
                color = Accent,
                topLeft = Offset(w * 0.20f, h * 0.28f),
                size = Size(w * 0.46f, h * 0.30f),
                cornerRadius = CornerRadius(w * 0.045f, w * 0.045f)
            )
            // 显示器支架
            drawLine(Color.White, Offset(w * 0.43f, h * 0.64f),
                Offset(w * 0.43f, h * 0.76f), strokeWidth = w * 0.06f)
            drawLine(Color.White, Offset(w * 0.28f, h * 0.79f),
                Offset(w * 0.58f, h * 0.79f), strokeWidth = w * 0.06f)
            // 手机小窗（右下，压在显示器前）
            drawRoundRect(
                color = Color.White,
                topLeft = Offset(w * 0.62f, h * 0.48f),
                size = Size(w * 0.26f, h * 0.40f),
                cornerRadius = CornerRadius(w * 0.07f, w * 0.07f)
            )
            drawRoundRect(
                color = Color(0xFF22C55E),
                topLeft = Offset(w * 0.67f, h * 0.55f),
                size = Size(w * 0.16f, h * 0.24f),
                cornerRadius = CornerRadius(w * 0.04f, w * 0.04f)
            )
            drawCircle(Color.White, radius = w * 0.045f,
                center = Offset(w * 0.75f, h * 0.83f))
        }
    }
}

/** 侧边栏入口小徽标：同风格几何符号 + 浅蓝玻璃底，不用廉价 emoji。 */
@Composable
internal fun NavBadge(id: String) {
    val (symbol, bg, fg) = NavBadgeStyles[id] ?: NavBadgeDefault
    val badgeShape = RoundedCornerShape(10.dp)
    Box(
        Modifier.size(34.dp).clip(badgeShape)
            .background(bg),
        contentAlignment = Alignment.Center
    ) {
        Text(symbol, color = fg, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
    }
}

/** 设备状态行：彩色状态点 + 白色半透明胶囊底，文字不截断可换行。 */
@Composable
internal fun DeviceStatusLine(text: String, ok: Boolean) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
            .background(if (ok) SettingsVisuals.successBgColor else Color(0xFFFFF7E6))
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier.size(7.dp).clip(CircleShape)
                .background(if (ok) SettingsVisuals.successInkColor else BusyAmber)
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text,
            color = if (ok) Color(0xFF15803D) else Color(0xFFB45309),
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium
        )
    }
}

/** 电脑快捷键一行：等宽胶囊，禁用时如实变灰。 */
@Composable
internal fun PcShortcutRow(items: List<PcShortcut>, enabled: Boolean,
    onClick: (PcShortcut) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.fillMaxWidth()) {
        items.forEach { b ->
            OutlinedButton(onClick = { onClick(b) },
                enabled = enabled,
                shape = PillShape,
                modifier = Modifier.weight(1f).heightIn(min = 40.dp),
                contentPadding = PaddingValues(horizontal = 2.dp,
                    vertical = 4.dp)) {
                Text(b.label, color = Accent, fontSize = 13.sp,
                    maxLines = 1)
            }
        }
    }
}

/**
 * 上下文占用环：底环浅灰，弧长按已用估算/实测上限，
 * 绿→黄→红随占用变色；上限未知（ratio=null）只画灰环，
 * 不编百分比。详情文字走无障碍描述，点胶囊弹窗里看全。
 */
@Composable
internal fun ContextRing(ratio: Float?, description: String,
                        size: Dp = 20.dp) {
    val arcColor = when {
        ratio == null -> SubInk.copy(alpha = 0.45f)
        ratio >= 0.9f -> Coral
        ratio >= 0.7f -> Color(0xFFD9822B)
        else -> Color(0xFF58C98B)
    }
    Canvas(Modifier.size(size).semantics {
        contentDescription = description
    }) {
        val stroke = 3.dp.toPx()
        val inset = stroke / 2f
        val arcSize = Size(this.size.width - stroke,
            this.size.height - stroke)
        drawArc(color = Color.White.copy(alpha = 0.75f),
            startAngle = 0f, sweepAngle = 360f, useCenter = false,
            topLeft = Offset(inset, inset), size = arcSize,
            style = Stroke(width = stroke))
        if (ratio != null && ratio > 0f) {
            drawArc(color = arcColor,
                startAngle = -90f,
                sweepAngle = 360f * ratio.coerceIn(0f, 1f),
                useCenter = false,
                topLeft = Offset(inset, inset), size = arcSize,
                style = Stroke(width = stroke,
                    cap = androidx.compose.ui.graphics
                        .StrokeCap.Round))
        }
    }
}

/** 紧凑开关：视觉缩小，保留可点面积。 */
@Composable
internal fun CompactSwitch(checked: Boolean,
    onCheckedChange: (Boolean) -> Unit) {
    Box(Modifier.size(width = 46.dp, height = 38.dp),
        contentAlignment = Alignment.Center) {
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White,
                checkedTrackColor = SettingsVisuals.accentColor,
                checkedBorderColor = SettingsVisuals.accentColor,
                uncheckedThumbColor = Color.White,
                uncheckedTrackColor = Color(0xFFD5DEE9),
                uncheckedBorderColor = Color(0xFFC4CFD9)
            ),
            modifier = Modifier.graphicsLayer {
                scaleX = 0.82f; scaleY = 0.82f
            }
        )
    }
}


/**
 * 密钥查看门：显示/复制已存密钥前先过系统验证（指纹或锁屏
 * 密码/图案）。指纹坏了也能走锁屏密码，系统弹窗自带入口。
 * 手机没设任何锁屏时无从验证，直接放行并明说（设备本身没锁，
 * 拦在这里没意义）。验证通过后 60 秒内同类操作不重复弹。
 * 不加新库：用系统 BiometricPrompt（minSdk 28 正好支持）。
 */
internal object SecretGate {
    @Volatile private var unlockedUntilMs = 0L

    fun recentlyUnlocked(): Boolean =
        System.currentTimeMillis() < unlockedUntilMs

    /** onResult(是否放行, 给用户看的一句话或空)。 */
    fun unlock(activity: android.app.Activity, what: String,
               onResult: (Boolean, String) -> Unit) {
        if (recentlyUnlocked()) { onResult(true, ""); return }
        // 没设锁屏：BiometricManager 查得到就直接放行明说
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            val bm = activity.getSystemService(
                android.hardware.biometrics.BiometricManager::class.java)
            // 权限被系统/ROM 剥掉时 canAuthenticate 会抛
            // SecurityException（2026-12-21 漏声明 USE_BIOMETRIC
            // 实崩）：查不到就当未知，继续走弹窗，绝不崩界面
            val can = runCatching { bm?.canAuthenticate(
                android.hardware.biometrics.BiometricManager
                    .Authenticators.BIOMETRIC_WEAK or
                android.hardware.biometrics.BiometricManager
                    .Authenticators.DEVICE_CREDENTIAL) }.getOrNull()
            if (can == android.hardware.biometrics.BiometricManager
                    .BIOMETRIC_ERROR_NONE_ENROLLED ||
                can == android.hardware.biometrics.BiometricManager
                    .BIOMETRIC_ERROR_NO_HARDWARE) {
                unlockedUntilMs = System.currentTimeMillis() + 60_000
                onResult(true,
                    "手机没设锁屏密码，直接显示了；建议给手机设锁屏")
                return
            }
        }
        // 弹窗构建/拉起同步抛错（权限缺失/ROM 怪癖）时
        // 失败关门：不显示、不崩，明说未显示
        try {
            val prompt = android.hardware.biometrics.BiometricPrompt
                .Builder(activity)
                .setTitle("验证后查看" + what)
                .setSubtitle("指纹或锁屏密码都可以")
                .apply {
                    if (android.os.Build.VERSION.SDK_INT >= 30) {
                        setAllowedAuthenticators(
                            android.hardware.biometrics.BiometricManager
                                .Authenticators.BIOMETRIC_WEAK or
                            android.hardware.biometrics.BiometricManager
                                .Authenticators.DEVICE_CREDENTIAL)
                    } else {
                        @Suppress("DEPRECATION")
                        setDeviceCredentialAllowed(true)
                    }
                }.build()
            prompt.authenticate(android.os.CancellationSignal(),
                activity.mainExecutor,
                object : android.hardware.biometrics.BiometricPrompt
                    .AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(
                        result: android.hardware.biometrics
                            .BiometricPrompt.AuthenticationResult) {
                        unlockedUntilMs =
                            System.currentTimeMillis() + 60_000
                        onResult(true, "")
                    }
                    override fun onAuthenticationError(
                        errorCode: Int, errString: CharSequence) {
                        // 没录指纹也没锁屏的老系统走这里：放行明说，
                        // 其余（取消/失败）不放行
                        if (errorCode == android.hardware.biometrics
                                .BiometricPrompt
                                .BIOMETRIC_ERROR_NO_DEVICE_CREDENTIAL ||
                            errorCode == android.hardware.biometrics
                                .BiometricPrompt
                                .BIOMETRIC_ERROR_NO_BIOMETRICS) {
                            unlockedUntilMs =
                                System.currentTimeMillis() + 60_000
                            onResult(true,
                                "手机没设锁屏密码，直接显示了；" +
                                "建议给手机设锁屏")
                        } else {
                            onResult(false, "没通过验证，未显示")
                        }
                    }
                })
        } catch (_: Exception) {
            onResult(false, "系统验证打不开，未显示")
        }
    }
}

internal fun findActivity(ctx: android.content.Context):
        android.app.Activity? {
    var c: android.content.Context? = ctx
    while (c is android.content.ContextWrapper) {
        if (c is android.app.Activity) return c
        c = c.baseContext
    }
    return c as? android.app.Activity
}

/** 复制密钥：打敏感标记，系统剪贴板预览隐藏（Android 13+）。 */
internal fun copySecretClip(ctx: android.content.Context,
                            text: String, label: String) {
    val clip = android.content.ClipData.newPlainText(label, text)
    if (android.os.Build.VERSION.SDK_INT >= 33) {
        clip.description.extras = android.os.PersistableBundle()
            .apply {
                putBoolean(android.content.ClipDescription
                    .EXTRA_IS_SENSITIVE, true)
            }
    }
    val cm = ctx.getSystemService(
        android.content.Context.CLIPBOARD_SERVICE)
        as android.content.ClipboardManager
    cm.setPrimaryClip(clip)
}

/**
 * 密钥栏右侧「显示/隐藏 + 复制」：统一入口，所有密钥/令牌/
 * 密码/配对码栏共用。栏里没字但有已存值（storedValue）时，
 * 验证后把已存值填回栏里显示；复制同理可直接复制已存值。
 */
@Composable
internal fun SecretTrailingActions(
    value: String, visible: Boolean,
    onVisibleChange: (Boolean) -> Unit,
    secretName: String,
    onNotice: (String) -> Unit,
    storedValue: () -> String = { "" },
    onLoadStored: (String) -> Unit = {}
) {
    val ctx = LocalContext.current
    fun withAuth(action: () -> Unit) {
        val act = findActivity(ctx)
        if (act == null) { onNotice("验证窗口打不开，未显示"); return }
        SecretGate.unlock(act, secretName) { ok, msg ->
            if (msg.isNotEmpty()) onNotice(msg)
            if (ok) action()
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(if (visible) "隐藏" else "显示", color = Accent,
            fontSize = 13.sp, maxLines = 1, softWrap = false,
            modifier = Modifier.clickable {
                if (visible) { onVisibleChange(false); return@clickable }
                withAuth {
                    if (value.isEmpty()) {
                        val stored = storedValue()
                        if (stored.isEmpty()) {
                            onNotice(secretName + "还没填，没有可显示的")
                            return@withAuth
                        }
                        onLoadStored(stored)
                    }
                    onVisibleChange(true)
                }
            }.padding(horizontal = 6.dp, vertical = 8.dp))
        Text("复制", color = Accent,
            fontSize = 13.sp, maxLines = 1, softWrap = false,
            modifier = Modifier.clickable {
                withAuth {
                    val text = value.ifEmpty { storedValue() }
                    if (text.isEmpty()) {
                        onNotice(secretName + "还没填，没有可复制的")
                    } else {
                        copySecretClip(ctx, text, secretName)
                        onNotice(secretName + "已复制" +
                            "（预览隐藏）；用完记得清剪贴板")
                    }
                }
            }.padding(horizontal = 6.dp, vertical = 8.dp))
    }
}

/** 带显示/复制的密钥输入框（Outlined 形），全应用统一。 */
@Composable
internal fun SecretOutlinedTextField(
    value: String, onValueChange: (String) -> Unit,
    label: String, secretName: String,
    onNotice: (String) -> Unit,
    modifier: Modifier = Modifier,
    shape: androidx.compose.ui.graphics.Shape = CardShape16,
    storedValue: () -> String = { "" }
) {
    var visible by remember { mutableStateOf(false) }
    OutlinedTextField(value, onValueChange,
        label = { Text(label) },
        singleLine = true,
        visualTransformation = if (visible)
            VisualTransformation.None
            else PasswordVisualTransformation(),
        trailingIcon = {
            SecretTrailingActions(value, visible,
                { visible = it }, secretName, onNotice,
                storedValue, onValueChange)
        },
        modifier = modifier, shape = shape)
}

/** 紧凑输入框：小标签在上、矮框在下，比大号 OutlinedTextField 省一半高。 */
@Composable
internal fun CompactModelField(
    label: String, value: String, onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier, password: Boolean = false,
    placeholder: String = "",
    secretName: String = "密钥",
    onNotice: (String) -> Unit = {},
    storedValue: () -> String = { "" }
) {
    var secretVisible by remember { mutableStateOf(false) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, color = SubInk, fontSize = 11.sp)
        Box(
            Modifier.fillMaxWidth().settingsSurface(
                shape = SettingsVisuals.controlShape,
                surfaceColor = Color.White.copy(alpha = 0.82f)
            ).padding(horizontal = 10.dp, vertical = 8.dp)
        ) {
            if (value.isEmpty() && placeholder.isNotEmpty()) {
                Text(placeholder, color = SubInk, fontSize = 13.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                BasicTextField(
                    value = value, onValueChange = onValueChange,
                    singleLine = true,
                    textStyle = TextStyle(color = Ink, fontSize = 14.sp),
                    cursorBrush = SolidColor(Accent),
                    visualTransformation = if (password &&
                        !secretVisible)
                        PasswordVisualTransformation()
                        else VisualTransformation.None,
                    modifier = Modifier.weight(1f))
                if (password) {
                    SecretTrailingActions(value, secretVisible,
                        { secretVisible = it }, secretName,
                        onNotice, storedValue, onValueChange)
                }
            }
        }
    }
}

/** 能力胶囊一排：绿✓支持 红✕不支持 橙△部分 灰?未证实，一眼看清。 */
@Composable
internal fun CapabilityChips(
    badges: List<Pair<String, String>>, prefix: String = ""
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        if (prefix.isNotEmpty()) {
            Text(prefix, color = SubInk, fontSize = 10.sp)
        }
        badges.forEach { (label, state) ->
            val c = when (state) {
                ModelCapabilities.YES -> Color(0xFF1E9E57)
                ModelCapabilities.NO -> Color(0xFFD93A2B)
                ModelCapabilities.PARTIAL -> Color(0xFFD9822B)
                else -> SubInk
            }
            Box(
                Modifier.weight(1f).clip(PillShape)
                    .background(c.copy(alpha = 0.12f))
                    .border(1.dp, c.copy(alpha = 0.55f), PillShape)
                    .padding(vertical = 1.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(label + ModelCapabilities.mark(state),
                    color = c, fontSize = 9.sp,
                    fontWeight = FontWeight.Bold, maxLines = 1)
            }
        }
    }
}

/** 壁纸预渲染模糊的计划：降采样目标尺寸 + 小图上的模糊半径。 */
internal data class WallpaperBlurPlan(
    val targetWidth: Int, val targetHeight: Int, val radiusPx: Int)

/**
 * 模糊降采样尺寸计算（纯逻辑可单测）。
 *
 * 根因：以前全屏 Modifier.blur 是 GPU 渲染效果层，侧栏滑入/
 * 界面滚动时整屏每帧重算模糊。改法：模糊越强细节越没用，
 * 先按模糊半径成比例降采样（双线性缩放本身就带平滑），
 * 在小图上一次盒式模糊算完缓存，显示时放大铺满，之后每帧
 * 只是贴一张静态图。blur<=0.1 或尺寸异常返回 null=不模糊，
 * 原图直显与以前一致。
 *
 * 半径换算：系统 RenderEffect 的模糊半径 r 实际高斯
 * sigma≈0.577r；三遍盒式模糊的 sigma≈盒半径，所以小图
 * 半径取 0.577*blurPx/降采样倍数，放大回去视觉接近原效果。
 * 像素总量再封顶约 200 万，怪尺寸大图也不把后台算爆。
 */
internal fun wallpaperBlurPlan(srcWidth: Int, srcHeight: Int,
    blurDp: Float, density: Float): WallpaperBlurPlan? {
    if (srcWidth <= 0 || srcHeight <= 0 || blurDp <= 0.1f ||
        density <= 0f) return null
    val blurPx = blurDp * density
    // blur>=1dp 时至少降采样 1.5 倍：全分辨率盒式模糊后台
    // 要算几百毫秒，1.5 倍降采样像素少一半多，放大平滑
    // 补的模糊量远小于目标 sigma，视觉看不出差别
    val minDivisor = if (blurDp >= 1f) 1.5f else 1f
    var divisor = (blurPx / 6f).coerceIn(minDivisor, 12f)
    val pixels = srcWidth.toLong() * srcHeight.toLong()
    val maxPixels = 2_000_000L
    if (pixels > maxPixels) divisor = maxOf(divisor,
        sqrt(pixels.toDouble() / maxPixels).toFloat())
    val targetWidth = (srcWidth / divisor).roundToInt()
        .coerceIn(1, srcWidth)
    val targetHeight = (srcHeight / divisor).roundToInt()
        .coerceIn(1, srcHeight)
    val radius = (0.577f * blurPx / divisor).roundToInt()
        .coerceAtLeast(1)
    return WallpaperBlurPlan(targetWidth, targetHeight, radius)
}

/**
 * 三遍可分离盒式模糊（纯逻辑可单测）：横+竖滑动窗口求和，
 * 每遍 O(像素数) 与半径无关；边缘复制钳制，不透边、不出
 * 透明边。输入数组不改，返回新数组。尺寸/半径异常原样
 * 返回副本，调用方兜底不崩。
 */
internal fun boxBlurPixels(pixels: IntArray, width: Int,
    height: Int, radius: Int, passes: Int = 3): IntArray {
    if (width <= 0 || height <= 0 || radius <= 0 || passes <= 0 ||
        pixels.size < width * height) return pixels.copyOf()
    val r = radius.coerceAtMost(64)
    val window = 2 * r + 1
    val half = window / 2
    var src = pixels.copyOf(width * height)
    var dst = IntArray(src.size)
    repeat(passes) {
        // 横向 src -> dst
        for (y in 0 until height) {
            val row = y * width
            var a = 0; var rr = 0; var g = 0; var b = 0
            for (i in -r..r) {
                val px = src[row + i.coerceIn(0, width - 1)]
                a += px ushr 24; rr += (px shr 16) and 0xFF
                g += (px shr 8) and 0xFF; b += px and 0xFF
            }
            for (x in 0 until width) {
                dst[row + x] = (((a + half) / window) shl 24) or
                    (((rr + half) / window) shl 16) or
                    (((g + half) / window) shl 8) or
                    ((b + half) / window)
                val outPx = src[row + (x - r).coerceIn(0, width - 1)]
                val inPx = src[row + (x + r + 1).coerceIn(0, width - 1)]
                a += (inPx ushr 24) - (outPx ushr 24)
                rr += ((inPx shr 16) and 0xFF) -
                    ((outPx shr 16) and 0xFF)
                g += ((inPx shr 8) and 0xFF) -
                    ((outPx shr 8) and 0xFF)
                b += (inPx and 0xFF) - (outPx and 0xFF)
            }
        }
        // 纵向 dst -> src
        for (x in 0 until width) {
            var a = 0; var rr = 0; var g = 0; var b = 0
            for (i in -r..r) {
                val px = dst[i.coerceIn(0, height - 1) * width + x]
                a += px ushr 24; rr += (px shr 16) and 0xFF
                g += (px shr 8) and 0xFF; b += px and 0xFF
            }
            for (y in 0 until height) {
                src[y * width + x] = (((a + half) / window) shl 24) or
                    (((rr + half) / window) shl 16) or
                    (((g + half) / window) shl 8) or
                    ((b + half) / window)
                val outPx = dst[(y - r).coerceIn(0, height - 1) *
                    width + x]
                val inPx = dst[(y + r + 1).coerceIn(0, height - 1) *
                    width + x]
                a += (inPx ushr 24) - (outPx ushr 24)
                rr += ((inPx shr 16) and 0xFF) -
                    ((outPx shr 16) and 0xFF)
                g += ((inPx shr 8) and 0xFF) -
                    ((outPx shr 8) and 0xFF)
                b += (inPx and 0xFF) - (outPx and 0xFF)
            }
        }
    }
    return src
}

/**
 * 预渲染模糊图缓存（4 槽）：聊天/侧栏/设置三处壁纸可能
 * 是不同图，各占一槽互不顶掉；同图同模糊直接命中，
 * 侧栏滑入首帧就是模糊图，不再每帧 GPU 模糊、也不重算。
 * 源图用弱引用比对身份，换壁纸后旧大图不被这里钉住
 * 不放；模糊图本身是降采样小图，常驻无妨。
 */
private object WallpaperBlurCache {
    private class Entry(
        val srcRef: java.lang.ref.WeakReference<
            androidx.compose.ui.graphics.ImageBitmap>,
        val blurKey: Int, val densityBits: Int,
        val value: androidx.compose.ui.graphics.ImageBitmap)

    private val entries = ArrayList<Entry>(4)

    @Synchronized
    fun get(src: androidx.compose.ui.graphics.ImageBitmap,
        key: Int, density: Float):
            androidx.compose.ui.graphics.ImageBitmap? {
        val hit = entries.firstOrNull {
            it.srcRef.get() === src && it.blurKey == key &&
                it.densityBits == density.toBits()
        } ?: return null
        entries.remove(hit); entries.add(0, hit)
        return hit.value
    }

    @Synchronized
    fun put(src: androidx.compose.ui.graphics.ImageBitmap,
        key: Int, density: Float,
        value: androidx.compose.ui.graphics.ImageBitmap) {
        entries.removeAll {
            it.srcRef.get() === src && it.blurKey == key &&
                it.densityBits == density.toBits()
        }
        entries.add(0, Entry(java.lang.ref.WeakReference(src),
            key, density.toBits(), value))
        while (entries.size > 4) entries.removeAt(entries.lastIndex)
    }
}

/** 后台算一张预渲染模糊图；任何失败返回 null，调用方显原图兜底。 */
private fun prerenderWallpaperBlur(
    src: androidx.compose.ui.graphics.ImageBitmap,
    blurDp: Float, density: Float):
        androidx.compose.ui.graphics.ImageBitmap? {
    val plan = wallpaperBlurPlan(src.width, src.height,
        blurDp, density) ?: return null
    val androidSrc = src.asAndroidBitmap()
    val scaled = if (plan.targetWidth == src.width &&
        plan.targetHeight == src.height) androidSrc
    else android.graphics.Bitmap.createScaledBitmap(
        androidSrc, plan.targetWidth, plan.targetHeight, true)
    val pixels = IntArray(plan.targetWidth * plan.targetHeight)
    scaled.getPixels(pixels, 0, plan.targetWidth, 0, 0,
        plan.targetWidth, plan.targetHeight)
    val blurred = boxBlurPixels(pixels, plan.targetWidth,
        plan.targetHeight, plan.radiusPx)
    val out = android.graphics.Bitmap.createBitmap(
        plan.targetWidth, plan.targetHeight,
        android.graphics.Bitmap.Config.ARGB_8888)
    out.setPixels(blurred, 0, plan.targetWidth, 0, 0,
        plan.targetWidth, plan.targetHeight)
    return out.asImageBitmap()
}

/**
 * 壁纸层：图片铺满 + 模糊 + 暗度 + 一层浅色，保证文字能看清。
 * 模糊走预渲染缓存（降采样+一次盒式模糊，后台算）：blur=0
 * 原图不变；算好前先显上一档模糊图（没有就原图），算失败
 * 兜底原图，不假装模糊成功。模糊值按整 dp 量化进缓存键
 * （设置里本来就只显示整数），拖滑杆不逐像素重算。
 */
@Composable
internal fun WallpaperLayer(
    bitmap: androidx.compose.ui.graphics.ImageBitmap?,
    blur: Float, dim: Float, modifier: Modifier = Modifier) {
    if (bitmap == null) return
    val density = LocalDensity.current.density
    val blurKey = if (blur <= 0.1f) 0
        else blur.roundToInt().coerceAtLeast(1)
    var blurred by remember(bitmap) {
        mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
    var failedKey by remember(bitmap) { mutableStateOf<Int?>(null) }
    // 同步查缓存：侧栏滑入首帧直接用预渲染图，不重算不闪原图
    val cached = if (blurKey > 0)
        WallpaperBlurCache.get(bitmap, blurKey, density) else null
    LaunchedEffect(bitmap, blurKey, density) {
        if (blurKey == 0 || cached != null) return@LaunchedEffect
        val result = withContext(Dispatchers.Default) {
            runCatching {
                prerenderWallpaperBlur(bitmap, blurKey.toFloat(), density)
            }.getOrNull()
        }
        if (result != null) {
            WallpaperBlurCache.put(bitmap, blurKey, density, result)
            blurred = result; failedKey = null
        } else {
            // 算失败兜底原图：记下失败档位，shown 不再拿
            // 上一档模糊图冒充这一档；下次进层/换档位重试
            failedKey = blurKey
        }
    }
    val shown = when {
        blurKey == 0 || blurKey == failedKey -> bitmap
        cached != null -> cached
        blurred != null -> blurred!!
        else -> bitmap
    }
    Box(modifier) {
        Image(shown, contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize()
                .graphicsLayer {
                    // 模糊会透边，略放大盖住边缘（与原 GPU 模糊同框）
                    val edgeScale = if (blurKey > 0) 1.06f else 1f
                    scaleX = edgeScale; scaleY = edgeScale
                })
        Box(Modifier.fillMaxSize().background(WallpaperWhiteOverlay))
        if (dim > 0.01f) {
            Box(Modifier.fillMaxSize()
                .background(Color.Black.copy(alpha = dim)))
        }
    }
}

/** 设置列表一行：缩略图/＋、名称、状态、恢复默认。选图只认整行点按一处，
 *  不再另放「更换」/右端＋重复入口（恢复默认是另一件事，保留）。 */
@Composable
internal fun AppearanceImageRow(label: String,
    bitmap: android.graphics.Bitmap?, avatar: Boolean,
    onPick: () -> Unit, onClear: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(CardShape16)
            .background(Color.White.copy(alpha = 0.72f))
            .border(1.dp, Color.White.copy(alpha = 0.95f), CardShape16)
            .clickable { onPick() }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier.size(if (avatar) 52.dp else 58.dp)
                .clip(if (avatar) CircleShape else ThumbShape14)
                .background(AppearanceThumbBrush)
                .border(1.dp, Color.White, if (avatar) CircleShape
                    else ThumbShape14),
            contentAlignment = Alignment.Center
        ) {
            if (bitmap != null) {
                Image(bitmap.asImageBitmap(), contentDescription = label,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize())
            } else {
                Text("＋", color = Accent, fontSize = 26.sp,
                    fontWeight = FontWeight.Bold)
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(label, color = Ink, fontSize = 15.sp,
                fontWeight = FontWeight.Bold)
            Text(if (bitmap != null) "已选图片，点这一行更换" else "点这一行选择图片",
                color = SubInk, fontSize = 12.sp)
        }
        if (bitmap != null) {
            Text("恢复", color = Coral, fontSize = 13.sp,
                modifier = Modifier.clickable { onClear() }.padding(8.dp))
        }
    }
}

@Composable
internal fun ChatAvatar(isUser: Boolean,
    bitmap: androidx.compose.ui.graphics.ImageBitmap?) {
    Box(
        // 头像不加阴影：每条消息一个阴影层，滚动时全在重绘
        Modifier.size(38.dp).clip(CardShape12)
            .border(1.dp, Color.White.copy(alpha = 0.9f), CardShape12)
            .background(if (isUser) UserAvatarBrush
                else AssistantAvatarBrush),
        contentAlignment = Alignment.Center
    ) {
        if (bitmap != null) {
            Image(bitmap,
                contentDescription = if (isUser) "我的头像" else "Aperio 头像",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize())
        } else {
            Text(if (isUser) "我" else "A", color = Color.White,
                fontSize = if (isUser) 15.sp else 10.sp,
                fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
internal fun BubbleTail(isUser: Boolean, color: Color) {
    // Path 只建一份复用：每条气泡一个尾巴，滚动重绘不重复分配
    val path = remember { androidx.compose.ui.graphics.Path() }
    Box(Modifier.padding(top = 13.dp)) {
        Canvas(Modifier.size(width = 8.dp, height = 12.dp)) {
            path.reset()
            path.apply {
                if (isUser) {
                    moveTo(0f, 0f); lineTo(size.width, size.height / 2)
                    lineTo(0f, size.height)
                } else {
                    moveTo(size.width, 0f); lineTo(0f, size.height / 2)
                    lineTo(size.width, size.height)
                }
                close()
            }
            drawPath(path, color)
        }
    }
}

internal fun replyChunksStatic(text: String): List<String> {
    if (text.length <= 720) return listOf(text)
    val out = ArrayList<String>()
    var start = 0
    while (text.length - start > 720) {
        // 只在 360~720 窗口内找换行：窗口内容齐了边界就定死，
        // 后面再追加也不会让已完成段落改边界重排
        var cut = text.indexOf('\n', start + 360)
        if (cut < 0 || cut > start + 720) cut = start + 720
        else cut += 1
        // 不劈开代理对（表情符号），免得段尾出乱码
        if (cut in 1 until text.length &&
            text[cut - 1].isHighSurrogate()) cut -= 1
        out += text.substring(start, cut)
        start = cut
    }
    out += text.substring(start)
    return out
}

/** 过程耗时：0.8秒 / 3.2秒 / 1分05秒，展开和摘要共用。 */
internal fun formatTraceDuration(ms: Long): String {
    if (ms <= 0L) return "0秒"
    val sec = ms / 1000.0
    if (sec < 60.0) return String.format(
        java.util.Locale.CHINA, "%.1f秒", sec)
    val totalSec = ms / 1000L
    return (totalSec / 60L).toString() + "分" +
        String.format(java.util.Locale.CHINA, "%02d秒", totalSec % 60L)
}
