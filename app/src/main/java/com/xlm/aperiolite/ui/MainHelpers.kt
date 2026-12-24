package com.xlm.aperiolite.ui

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import com.xlm.aperiolite.data.ModelCapabilities
import com.xlm.aperiolite.data.Msg
import com.xlm.aperiolite.data.SidebarShortcut
import org.json.JSONArray
import org.json.JSONObject

// 常量正则只编译一次：原先每次调用都重新编译，费电费时；表达式原文未动。
private val cachedRegexMainHelpers1 by lazy { Regex("(?i)(password|passwd|api[_-]?key|secret|token|bearer)\\s*[:=]\\s*\\S+") }
private val cachedRegexMainHelpers2 by lazy { Regex("(密码|密钥|令牌|配对码|邀请码)\\s*[:：]?\\s*\\S+") }
private val cachedRegexMainHelpers3 by lazy { Regex("sk-[A-Za-z0-9_-]{8,}") }
private val cachedRegexMainHelpers4 by lazy { Regex("AQ\\.[A-Za-z0-9_-]{8,}") }
private val cachedRegexMainHelpers5 by lazy { Regex("gh[pousr]_[A-Za-z0-9]{20,}") }
private val cachedRegexMainHelpers6 by lazy { Regex("(?i)authorization\\s*[:=]") }

// 从 MainActivity.kt 顶部拆出（2026-12-17 大文件拆分）：主题色/画刷、
// 顶层 helper、关于页全文。同包 internal，MainActivity 调用处不改名。

// Aperio 独有布局「光轨台面」：顶部玻璃胶囊+聊天/工作切换+台面卡+光轨时间轴+底部浮岛。
// 只借简洁，不照搬 Gemini；侧边栏/设置/头像保留，只有聊天、工作两区。
internal val Cream = Color(0xFFFFF6EA)
internal val SkyBg = Color(0xFFE3F0FF)
internal val Ink = Color(0xFF243447)
internal val SubInk = Color(0xFF7A8AA0)
internal val Accent = Color(0xFF5BA8E6)
internal val AccentLight = Color(0xFF8FC7F2)
internal val BusyAmber = Color(0xFFFFC46B)
internal val Coral = Color(0xFFFF7A6B)
internal val PinkCard = Color(0xFFFFE3EC)

/** 电脑快捷键：cap 是 capabilities 里要有的能力，kind/text 是协议命令。
 *  免确认直接发（用户已定），危险类由电脑端协议层拦截。 */
@Immutable
internal data class PcShortcut(val label: String, val cap: String,
    val kind: String, val text: String = "")


/** 能力探测年龄话术：返回（文字, 是否超 30 天待复测）。没测过返回空。 */
internal fun capsAgeText(caps: ModelCapabilities): Pair<String, Boolean> {
    if (!caps.checked) return "" to false
    val days = ((System.currentTimeMillis() - caps.checkedAt) /
        86_400_000L).coerceAtLeast(0L)
    val date = java.text.SimpleDateFormat("yyyy年M月d日",
        java.util.Locale.CHINA).format(java.util.Date(caps.checkedAt))
    val age = when {
        days <= 0L -> "今天测的"
        days == 1L -> "昨天测的"
        else -> days.toString() + " 天前测的"
    }
    val stale = days > 30L
    return ("能力实测于 " + date + "（" + age + "）" +
        if (stale) " · 超过 30 天，待复测，点「测能力」更新" else "") to stale
}

/** 剪贴板内容像不像敏感信息（密码/密钥/令牌/配对码）：像就打敏感标记。 */
internal fun isSensitiveClip(text: String): Boolean {
    if (text.isBlank()) return false
    val patterns = listOf(
        cachedRegexMainHelpers1,
        cachedRegexMainHelpers2,
        cachedRegexMainHelpers3,
        cachedRegexMainHelpers4,
        cachedRegexMainHelpers5,
        cachedRegexMainHelpers6)
    return patterns.any { it.containsMatchIn(text) }
}

/** 整段对话导出文本：Markdown 或纯文本，带标题/导出时间/每条时刻（有才写）。 */
internal fun chatExportText(title: String, list: List<Msg>,
                           markdown: Boolean): String {
    val stamp = java.text.SimpleDateFormat("yyyy年M月d日 HH:mm",
        java.util.Locale.CHINA).format(java.util.Date())
    val sb = StringBuilder()
    if (markdown) {
        sb.append("# ").append(title.ifBlank { "对话" }).append("\n\n")
        sb.append("> Aperio 导出于 ").append(stamp)
            .append("，共 ").append(list.size).append(" 条\n")
    } else {
        sb.append(title.ifBlank { "对话" }).append("\n")
        sb.append("Aperio 导出于 ").append(stamp)
            .append("，共 ").append(list.size).append(" 条\n")
    }
    list.forEach { m ->
        val who = when (m.role) {
            "user" -> "我"; "assistant" -> "Aperio"; else -> m.role
        }
        val at = if (m.at > 0L) " · " + java.text.SimpleDateFormat(
            "yyyy年M月d日 HH:mm", java.util.Locale.CHINA)
            .format(java.util.Date(m.at)) else ""
        sb.append("\n")
        if (markdown) sb.append("## ").append(who).append(at).append("\n\n")
        else sb.append("【").append(who).append(at).append("】\n")
        sb.append(m.text.trim()).append("\n")
    }
    return sb.toString()
}

/** 单个快捷模块导出 JSON（带类型标记，导入时按同一套校验认）。 */
internal fun shortcutExportJson(sc: SidebarShortcut): String =
    JSONObject().put("type", "aperio-shortcut").put("version", 1)
        .put("title", sc.title).put("kind", sc.kind)
        .put("target", sc.target).put("arg", sc.arg).toString(2)

/**
 * 解析导入的快捷文件：认导出 JSON，也认单个对象/数组里第一个。
 * 校验与添加快捷表单同一套：名字必填≤24、类型只认
 * app/script/command、目标必填、参数≤500。返回（快捷或 null, 失败话）。
 */
internal fun parseShortcutImport(
    raw: String): Pair<SidebarShortcut?, String> {
    val text = raw.trim()
    if (text.isEmpty()) return null to "文件是空的，未导入"
    if (text.length > 64_000) return null to "文件太大，不像快捷文件，未导入"
    val o = try {
        when {
            text.startsWith("[") -> JSONArray(text).optJSONObject(0)
            else -> JSONObject(text).let { obj ->
                obj.optJSONObject("shortcut") ?: obj }
        }
    } catch (_: Exception) { null }
        ?: return null to "不是快捷 JSON 文件，未导入"
    val type = o.optString("type").trim()
    if (type.isNotEmpty() && type != "aperio-shortcut")
        return null to "这不是 Aperio 快捷文件，未导入"
    val title = o.optString("title").trim().take(24)
    val kind = o.optString("kind").trim()
    val target = o.optString("target").trim().take(300)
    val arg = o.optString("arg").trim().take(500)
    return when {
        title.isEmpty() -> null to "快捷名字是空的，未导入"
        kind !in setOf("app", "script", "command") ->
            null to "快捷类型不对（只认应用/脚本/命令），未导入"
        target.isEmpty() -> null to "快捷目标是空的，未导入"
        else -> SidebarShortcut(
            "sc" + System.currentTimeMillis(), title, kind,
            target, if (kind == "command") target else arg) to ""
    }
}

/** Muse/电脑专用对话页的一条记录：我说的话 + 对方回复。 */
@Immutable
internal data class PeerMsg(val mine: String, val reply: String,
    val status: String, val at: Long)

/** 系统返回分层：先关最上层，返回要关的层名；空串=不拦截（退出应用）。 */
internal fun auditBackLayer(showSidebar: Boolean, peerChat: String?,
    showSettings: Boolean, settingsSection: String, callActive: Boolean,
    zone: String, openWorkId: Long?): String = when {
    showSidebar -> "sidebar"
    peerChat != null -> "peer"
    showSettings && settingsSection != "settings" -> "settingsSection"
    showSettings -> "settings"
    callActive -> "call"
    zone == "work" && openWorkId != null -> "workPage"
    zone == "work" -> "workZone"
    else -> ""
}

/** 本轮没带 tools 时模型返回的 tool_calls 一律不执行。 */
internal fun auditToolCallsExecutable(withTools: Boolean,
    callCount: Int): Boolean = withTools && callCount > 0

// 工具参数上限与解析层同级（2026-12-24 原 16000 把
// 长文档/代码参数整批拒执行）：20 万字内原样进解析层
internal const val AUDIT_MAX_TOOL_ARG_CHARS = 200_000
internal const val AUDIT_MAX_STREAM_CHARS = 200_000
internal const val AUDIT_MAX_STREAM_MS = 10 * 60_000L

/** 工具参数超限：明说不执行，绝不截断后猜着跑。 */
internal fun auditToolArgTooLong(args: String): Boolean =
    args.length > AUDIT_MAX_TOOL_ARG_CHARS
internal val PinkNode = Color(0xFFF49AC1)
internal val ChipColors = listOf(
    Color(0xFFFFD9E2), Color(0xFFFFE9B8), Color(0xFFD6EBFF), Color(0xFFCDEEDD)
)
// AP1 式卡片胶囊层次：浅色渐变 + 白边 + 轻阴影，整体协调不花
internal val ChipGradients = listOf(
    listOf(Color(0xFFFFE3EC), Color(0xFFFFC9D6)),
    listOf(Color(0xFFD6EBFF), Color(0xFFBFE0FA)),
    listOf(Color(0xFFCDEEDD), Color(0xFFAEE6C8)),
    listOf(Color(0xFFFFF0C9), Color(0xFFFFE0A3))
)

// 气泡/头像渐变只建一次：滚动时每条消息重建 Brush 是白费帧
internal val UserBubbleBrush = Brush.linearGradient(listOf(AccentLight, Accent))
internal val AssistantBubbleBrush = Brush.linearGradient(
    listOf(Color.White.copy(alpha = 0.96f), Color.White.copy(alpha = 0.92f)))
internal val SelectedBubbleBrush = Brush.linearGradient(
    listOf(Color(0xFFD6EBFF), Color(0xFFD6EBFF)))
internal val UserAvatarBrush = Brush.linearGradient(
    listOf(Color(0xFFFFC9D6), PinkNode))
internal val AssistantAvatarBrush = Brush.linearGradient(
    listOf(AccentLight, Accent))
internal val TopGlassBrush = Brush.horizontalGradient(listOf(
    AccentLight.copy(alpha = 0.70f), Color.White.copy(alpha = 0.55f),
    Color(0xFFFFD9E2).copy(alpha = 0.55f), Accent.copy(alpha = 0.70f)))
// 模型页流光玻璃窗口底：蓝→白→粉流光，够不透明保证字看得清
internal val ModelGlassBrush = Brush.linearGradient(listOf(
    Color(0xFFD6EBFF).copy(alpha = 0.96f),
    Color.White.copy(alpha = 0.94f),
    Color(0xFFFFE3EC).copy(alpha = 0.94f),
    Color(0xFFEAF3FF).copy(alpha = 0.96f)))

/** 从应用目录读外观图片，采样解码防大图占内存；坏图返回 null 走默认。 */
internal fun decodeAppearanceBitmap(file: java.io.File): android.graphics.Bitmap? =
    try {
        val bounds = android.graphics.BitmapFactory.Options()
            .apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) null else {
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= 1200 ||
                bounds.outHeight / (sample * 2) >= 1200) sample *= 2
            android.graphics.BitmapFactory.decodeFile(
                file.absolutePath,
                android.graphics.BitmapFactory.Options()
                    .apply { inSampleSize = sample })
        }
    } catch (_: Exception) { null }

/** 按预览的缩放/左右/上下裁剪，并压到目标最大边。 */
internal fun cropAppearanceBitmap(src: android.graphics.Bitmap, aspect: Float,
    zoom: Float, offsetX: Float, offsetY: Float,
    maxDim: Int): android.graphics.Bitmap {
    val srcAspect = src.width.toFloat() / src.height.toFloat()
    var cropW: Int
    var cropH: Int
    if (srcAspect > aspect) {
        cropH = src.height
        cropW = (src.height * aspect).toInt().coerceIn(1, src.width)
    } else {
        cropW = src.width
        cropH = (src.width / aspect).toInt().coerceIn(1, src.height)
    }
    val z = zoom.coerceIn(1f, 3f)
    cropW = (cropW / z).toInt().coerceIn(1, src.width)
    cropH = (cropH / z).toInt().coerceIn(1, src.height)
    val maxLeft = (src.width - cropW).coerceAtLeast(0)
    val maxTop = (src.height - cropH).coerceAtLeast(0)
    val left = ((maxLeft / 2f) + offsetX.coerceIn(-1f, 1f) * maxLeft / 2f)
        .toInt().coerceIn(0, maxLeft)
    val top = ((maxTop / 2f) + offsetY.coerceIn(-1f, 1f) * maxTop / 2f)
        .toInt().coerceIn(0, maxTop)
    var out = android.graphics.Bitmap.createBitmap(src, left, top, cropW, cropH)
    val scale = minOf(1f, maxDim.toFloat() / maxOf(out.width, out.height))
    if (scale < 1f) {
        out = android.graphics.Bitmap.createScaledBitmap(
            out, (out.width * scale).toInt().coerceAtLeast(1),
            (out.height * scale).toInt().coerceAtLeast(1), true)
    }
    return out
}


/** 配对二维码：内容是 Aperio 配对 JSON，扫码/截图给对方即可配对，不手填地址令牌。 */
internal fun pairQrBitmap(text: String): android.graphics.Bitmap? = try {
    val matrix = com.google.zxing.qrcode.QRCodeWriter().encode(
        text, com.google.zxing.BarcodeFormat.QR_CODE, 720, 720)
    val bmp = android.graphics.Bitmap.createBitmap(
        720, 720, android.graphics.Bitmap.Config.ARGB_8888)
    for (x in 0 until 720) for (y in 0 until 720) {
        bmp.setPixel(x, y, if (matrix[x, y])
            android.graphics.Color.BLACK else android.graphics.Color.WHITE)
    }
    bmp
} catch (_: Exception) { null }


// 生成图片/视频气泡标记：顶层编一次，气泡重组不重复编译正则
internal val GeneratedMediaRegex =
    Regex("\\[生成(图片|视频)：(content://[^\\]]+)\\]")
internal val GeneratedMediaStripRegex =
    Regex("\\n?\\[生成(图片|视频)：[^\\]]+\\]")

// 关于页完整说明：页面只放简洁版，全文在这，弹窗看/导出文件共用一份
internal const val ABOUT_DOC = """# Aperio 使用说明

装在手机上的 AI 助手：能听、能聊、能办事、能记住。
聊天区直接说话办事，重任务进工作区；直达优先、直接执行（只有真支付购买类先确认，生成图片/视频不确认），随时可停。
模型走云端接口（免费优先）或本地小模型，密钥只加密存在本机。
覆盖安装不丢数据，不要先卸载。

## 聊天与工作
- 聊天：打字、语音、拍照都能发，能聊也能直接办事；长按消息可转工作区、复制、引用、朗读。
- 回复过程：每条回复底部显示完成时间和过程摘要（几步、用时多久），默认收起；点「展开」看详细流程——每一步的时刻、相对耗时、调用了哪个模型/工具和参数、成败。过程随回复存盘，重启/备份恢复后还在；旧回复没记过程的不编。长回复流式做了增量渲染优化，越长越不卡。
- 回复中补充：Aperio 回复或执行时不用等，直接打字或语音发补充，它会把原要求和补充合并理解接着办，不排队；说「停」立刻停。
- 记忆与指令：你交代的长期规矩（以后都…、不要…、回复简短点、叫我…）会记住并每次遵守，改口以新说法为准；家人/生日/住址等长期事实也会记，设置里可看可删。
- 听懂优化：语音识别的同音错字（威信/斗音/高得地图这类）会先保守纠正再理解，多候选选最像指令的一条；实在听不懂会反问确认，不乱猜执行。
- 工作区：重任务单独一页跑，进度和结果都留在这页。
- 通话：点右上「通话」后一直听，答完自动接着听，不用一句一点；5 分钟没声音才自动挂（先提醒一次）。点胶囊「看屏」或说「打开看屏」，切到别的应用边找边问：问这个页面时才截一次当前屏给模型，不用自己截图；右下角小胶囊可关看屏/挂断。看图要用看图模型（如 glm-4v-flash），纯聊天模型只按屏幕文字答。问时间/打开应用这类直接办并念结果，危险操作也直接办；生成图片/视频也直接办不确认。切出去时小胶囊会显示听到的字和回答。
- 唤醒：喊「小欧小欧」底部弹出倾听胶囊，接着说指令，听完在底部窗里展开回答、就在窗里办完，不拉起 AP；答完马上能再喊。唤醒待命是本机离线听词（断网也能喊醒），喊醒后听指令要联网，断网会明说；设置里可切回旧在线待命；灵敏度在设置→权限里调；待命时本机听声会显示麦克风指示点（听到像说话才联网识别，不是一直上传），通知栏「暂停唤醒」不用进应用就能关；锁屏弹不出来多半是全屏通知没开，设置→权限唤醒区有开启入口。

## 模型
- 顶部胶囊切换模型与思考程度。
- 设置→模型配置是窗口化的：主页只看当前模型和各供应商，点供应商进窗口看它下面的模型（切换/测能力/测试全部/添加模型），点「参数编辑」进窗口填接口和密钥，先点「① 拉取模型列表」选模型（每个模型标了预计能力），再点「② 检测能力」实测工具/看图/思考/流式/生图/生视频（生图生视频不真生成防扣费），保存关窗口。本地模型也在主页单独窗口里。添加供应商里有 Google Gemini 预设（原生通道：AQ. 开头的新密钥自动走 x-goog-api-key，不用换旧密钥；已有自定义配置填 Google 地址也会自动归到 Gemini 并切原生）、ScaleDown 预设（默认 toolcall，只回工具选择、不能聊天；检测和测试会自动带 tools，不会误报不可用）和 AMD 预设（中国区 Token Factory 免费模型，默认 GLM-5.3-Flash，拉列表可换在线模型，网页拿密钥直达代币工厂）。配好 toolcall 后自动工具路由：纯聊天模型（如 glm-4-flash）负责说话，toolcall 在后台自动选工具，不用手动切换——当前选中 toolcall 也能直接聊和办事，自动借聊天模型说话；选了工具直接真执行后由聊天模型汇总（只有真支付购买类先确认），闲聊直接答。
- 添加文件：底部「文件」选好先挂在输入框上方，文本/Word/Excel/PPT/压缩包在本机提取文字，写一句要求发送就按要求分析（长文件自动分段）；PDF/视频/二进制普通模型读不了，会明说去设备空间 Muse 对话页发，附件不丢。系统文档选择器不在时自动改走文件管理器/相册路线。
- Muse 直控：不用打开网页、不用填 API，直接跟 Muse 说要办的事，它发结构化指令 AP 执行并回执（设备空间配对一次）。
- 生成图片/视频：说「来个国风美女视频」「把这段做成视频」「照这个画面来一段」「来张山水壁纸」都行，不用固定句式，按已配模型能力走（检测里生图/生视频△表示账号可调生成模型，智谱 cogview/cogvideo 有免费档），直接生成不确认（可能扣额度）；生成进度实时显示，图片直接在对话里看、视频点开播放，也存相册 Aperio 文件夹。视频等太久可点停止先停等，说「继续生成视频」接着等，不重复扣费；没配支持生成的供应商会明说。

## 圈选与小组件
- 圈选翻译/搜索：悬浮云朵或长按底部横条触发，圈住文字或整页翻译，译文直接盖回原文位置（点屏幕看原文），也能搜原文。
- 桌面小组件：长按桌面添加，可输入文字、说话、圈选、打开 AP，快捷指令可编辑。

## 设备空间与备份
- 设备空间：连电脑传文件、发命令；设备互连让手机/平板同一 WiFi 直连，陌生人凭临时邀请码（或扫码）连，连上可传文件、控制（响铃/手电/音量/媒体）、同步剪贴板和收藏快捷，权限按设备开关、可撤销；侧边栏点头像一带进入。
- 备份：设置→备份，可选 Muse 中转、GitHub、本地文件；记住备份密码，恢复要用同一个。

## 脚本与包
- 导入真代码插件，看过代码再启用；必要项只能开关不能删。

## 权限与安全
- 权限用到才申请；除真支付购买类先确认，生成图片/视频不确认，其他操作直接执行，点停止立刻停。
- 权限守护（设置→权限，默认开）：开过的 root/悬浮窗/无障碍/小窗等掉了，
  回前台、开机、覆盖安装后自动检测，root 还在就自动补回；不想自动补可关守护。
- 密钥加密存在本机，不上传。

## 更新
- 设置→关于→检查更新：能增量就只下差分包合成安装，对不上自动整包。
- 源码仓库：github.com/lxm5440-ai/AperioLite
"""
