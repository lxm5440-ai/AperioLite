package com.xlm.aperiolite.ui

import androidx.compose.runtime.staticCompositionLocalOf

/**
 * P0 界面交互审计辅助：
 * 1. 消息文本选区外部点击清除信号（LocalSelectionClearTick）；
 * 2. 弹层关闭保护策略（明确保护编辑内容、删除确认、清空确认弹窗，避免全局误关）；
 * 3. 窄屏顶部栏紧凑布局规格。
 */
val LocalSelectionClearTick = staticCompositionLocalOf { 0 }

object UiInteractionGuard {

    enum class OverlayKind {
        MODEL_MENU,
        ATTACHMENT_MENU,
        TOP_MENU,
        SETTINGS_SHEET,
        VOICE_SETTINGS,
        IMAGE_PREVIEW,
        EDIT_CONTENT_DIALOG,
        DELETE_CONFIRM_DIALOG,
        CLEAR_CONFIRM_DIALOG,
        PAYMENT_CONFIRM_DIALOG
    }

    data class DismissPolicy(
        val dismissOnOutsideTap: Boolean,
        val dismissOnBackPress: Boolean,
        val requireExplicitAction: Boolean
    )

    data class TopBarLayoutSpec(
        val isNarrow: Boolean,
        val horizontalPaddingDp: Int,
        val itemSpacingDp: Int,
        val showCallLabelText: Boolean,
        val capsuleMaxWeight: Float
    )

    /**
     * 为不同弹层返回合理的关闭策略：
     * - 轻量菜单（模型菜单、附件菜单、顶部菜单、设置面板）支持点击外部和返回键关闭；
     * - 保护性弹窗（编辑内容、删除确认、清空确认、付款确认）禁止误触外部关闭。
     */
    fun policyFor(kind: OverlayKind): DismissPolicy = when (kind) {
        OverlayKind.MODEL_MENU,
        OverlayKind.ATTACHMENT_MENU,
        OverlayKind.TOP_MENU,
        OverlayKind.SETTINGS_SHEET,
        OverlayKind.VOICE_SETTINGS,
        OverlayKind.IMAGE_PREVIEW -> DismissPolicy(
            dismissOnOutsideTap = true,
            dismissOnBackPress = true,
            requireExplicitAction = false
        )
        OverlayKind.EDIT_CONTENT_DIALOG,
        OverlayKind.DELETE_CONFIRM_DIALOG,
        OverlayKind.CLEAR_CONFIRM_DIALOG,
        OverlayKind.PAYMENT_CONFIRM_DIALOG -> DismissPolicy(
            dismissOnOutsideTap = false,
            dismissOnBackPress = false,
            requireExplicitAction = true
        )
    }

    /** 窄屏（< 360dp）自适应顶部栏间距与按钮文字显隐。 */
    fun topBarSpec(screenWidthDp: Int): TopBarLayoutSpec {
        val narrow = screenWidthDp < 360
        return if (narrow) {
            TopBarLayoutSpec(
                isNarrow = true,
                horizontalPaddingDp = 8,
                itemSpacingDp = 4,
                showCallLabelText = false,
                capsuleMaxWeight = 1f
            )
        } else {
            TopBarLayoutSpec(
                isNarrow = false,
                horizontalPaddingDp = 12,
                itemSpacingDp = 6,
                showCallLabelText = true,
                capsuleMaxWeight = 1f
            )
        }
    }
}
