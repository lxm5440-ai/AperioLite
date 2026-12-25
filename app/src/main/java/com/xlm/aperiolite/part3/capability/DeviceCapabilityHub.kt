package com.xlm.aperiolite.part3.capability

import java.util.concurrent.ConcurrentHashMap

/**
 * Android 系统能力连接与统一权限管理（第三部分 · 模块四）：
 * - 统一管理相机、相册、视频、文件、剪贴板、通知读取、分享、联系人、日历、下载能力；
 * - 严格校验 Android 10+ 剪贴板前台读取限制、文件下载路径穿越与危险扩展名防护；
 * - 提供清晰的平台桥接契约，方便对接现有 FilePickers / Ap1DeviceTools / WorkspaceFiles。
 */
enum class DeviceCapabilityType(val requiresRuntimePermission: Boolean, val riskLevel: String) {
    CAMERA(true, "SENSITIVE"),
    PHOTO_PICKER(false, "STANDARD"),
    VIDEO_PICKER(false, "STANDARD"),
    FILE_PICKER(false, "STANDARD"),
    CLIPBOARD_READ(false, "SENSITIVE"),
    CLIPBOARD_WRITE(false, "STANDARD"),
    NOTIFICATION_LISTENER(true, "CRITICAL"),
    SHARE_RECEIVE(false, "STANDARD"),
    SHARE_SEND(false, "STANDARD"),
    CONTACTS_READ(true, "SENSITIVE"),
    CALENDAR_READ(true, "SENSITIVE"),
    CALENDAR_WRITE(true, "SENSITIVE"),
    FILE_DOWNLOAD(false, "STANDARD")
}

enum class CapabilityGrantState { GRANTED, DENIED, NOT_REQUESTED, REVOKED }

data class SharePayload(
    val mimeType: String,
    val text: String = "",
    val uriStrings: List<String> = emptyList()
)

data class ClipboardReadRequest(
    val isAppInForeground: Boolean,
    val userInitiated: Boolean
)

class DeviceCapabilityManager {
    private val states = ConcurrentHashMap<DeviceCapabilityType, CapabilityGrantState>()

    companion object {
        private val BLOCKED_EXTENSIONS = setOf("apk", "dex", "so", "sh", "bat", "exe", "js")

        /** 清洗下载文件名，防止路径穿越（../）与危险可执行后缀。 */
        fun sanitizeDownloadFileName(rawName: String): Result<String> {
            val base = rawName.trim().substringAfterLast('/').substringAfterLast('\\')
            if (base.isBlank() || base == "." || base == "..") {
                return Result.failure(IllegalArgumentException("非法文件名"))
            }
            val cleaned = base.replace(Regex("[^A-Za-z0-9._\\-\\u4e00-\\u9fa5]"), "_")
            val ext = cleaned.substringAfterLast('.', "").lowercase()
            if (ext in BLOCKED_EXTENSIONS) {
                return Result.failure(SecurityException("出于安全考虑，禁止自动保存 .$ext 文件"))
            }
            return Result.success(cleaned.take(120))
        }
    }

    fun updatePermission(type: DeviceCapabilityType, state: CapabilityGrantState) {
        states[type] = state
    }

    fun revoke(type: DeviceCapabilityType) {
        states[type] = CapabilityGrantState.REVOKED
    }

    fun getState(type: DeviceCapabilityType): CapabilityGrantState =
        states[type] ?: if (type.requiresRuntimePermission) {
            CapabilityGrantState.NOT_REQUESTED
        } else {
            CapabilityGrantState.GRANTED
        }

    fun canUse(type: DeviceCapabilityType): Boolean =
        getState(type) == CapabilityGrantState.GRANTED

    /** 检查是否允许执行剪贴板读取（遵守 Android 10+ 前台与用户触发限制）。 */
    fun checkClipboardReadAllowed(request: ClipboardReadRequest): Result<Unit> {
        if (!request.isAppInForeground) {
            return Result.failure(SecurityException("应用处于后台，按 Android 系统限制禁止读取剪贴板"))
        }
        if (!request.userInitiated) {
            return Result.failure(SecurityException("剪贴板读取必须由用户主动触发"))
        }
        if (!canUse(DeviceCapabilityType.CLIPBOARD_READ) && getState(DeviceCapabilityType.CLIPBOARD_READ) == CapabilityGrantState.REVOKED) {
            return Result.failure(SecurityException("剪贴板读取权限已被用户撤销"))
        }
        return Result.success(Unit)
    }

    /** 验证分享载荷是否合法且安全（禁止空载荷与 file:// 明文路径外泄）。 */
    fun validateSharePayload(payload: SharePayload): Result<SharePayload> {
        if (payload.mimeType.isBlank()) {
            return Result.failure(IllegalArgumentException("分享 MIME 类型不能为空"))
        }
        if (payload.text.isBlank() && payload.uriStrings.isEmpty()) {
            return Result.failure(IllegalArgumentException("分享内容不能为空"))
        }
        val unsafe = payload.uriStrings.firstOrNull {
            val low = it.trim().lowercase()
            low.startsWith("file://") || low.startsWith("javascript:")
        }
        if (unsafe != null) {
            return Result.failure(SecurityException("禁止直接分享不安全 URI: $unsafe"))
        }
        return Result.success(payload)
    }

    fun listSummary(): Map<DeviceCapabilityType, CapabilityGrantState> =
        DeviceCapabilityType.values().associateWith { getState(it) }
}
