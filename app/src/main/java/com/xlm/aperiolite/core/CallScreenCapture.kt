package com.xlm.aperiolite.core

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import com.xlm.aperiolite.tools.ApAccessibilityService
import com.xlm.aperiolite.ui.FloatingDotService
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * 通话看屏：只在用户打开「看屏」并问到当前页面时截一次当前屏，
 * 不定时截、不后台偷看。通道按已授权择优：根 → Shizuku → 无障碍截图；
 * 同时带上无障碍读到的屏幕文字，给看不了图的模型兜底。
 * 截之前先藏悬浮胶囊，免得把自己的胶囊截进去；截完恢复。
 *
 * 好用性（v0.53.68）：通道总预算 7 秒（根卡住给 Shizuku 留机会），
 * 10 秒没结果先明说但不急着恢复胶囊——旧版超时先恢复，迟到的截图
 * 会把自家胶囊截进去；截图 1440 宽看清小字，太大自动降档不拖上传；
 * 屏幕文字去掉自家胶囊/重复行，模型不被自己的状态文案带偏。
 */
object CallScreenCapture {
    data class Result(
        val imageDataUri: String = "",
        val screenText: String = "",
        val packageName: String = "",
        val channelLabel: String = "",
        val error: String = ""
    ) {
        val hasScreen: Boolean get() =
            imageDataUri.isNotEmpty() || screenText.isNotBlank()
    }

    fun channelReady(): Boolean =
        ChannelPolicy.bestShellChannel() != null ||
            ApAccessibilityService.instance != null

    fun capture(ctx: Context, onDone: (Result) -> Unit) {
        // 截图排除名单：当前应用在名单里就不截，明说不偷偷截
        if (com.xlm.aperiolite.tools.FreefallState.isCaptureExcluded(
                ctx, ApAccessibilityService.lastPackage)) {
            Handler(Looper.getMainLooper()).post {
                onDone(Result(error = "当前应用在截图排除名单里，" +
                    "没看屏。要看先切到别的应用或取消排除"))
            }
            return
        }
        val main = Handler(Looper.getMainLooper())
        val callbackDone = AtomicBoolean(false)
        val restored = AtomicBoolean(false)
        // 虚拟屏小窗也藏：不然截到小窗自己，模型看的是
        // 小窗不是当前应用；截完恢复并刷新画面
        val virtualHidden = com.xlm.aperiolite.ui
            .VirtualScreenService.hideForExternal()
        FloatingDotService.withOverlayHidden { restore ->
            fun restoreOnce() {
                if (!restored.compareAndSet(false, true)) return
                restore()
                if (virtualHidden) com.xlm.aperiolite.ui
                    .VirtualScreenService.showAfterExternal()
            }
            // 回调只发一次；restoreNow=false 时先回话、胶囊继续藏着，
            // 等真截完再恢复，免得迟到截图截到自家胶囊
            fun finish(result: Result, restoreNow: Boolean = true) {
                if (restoreNow) restoreOnce()
                if (!callbackDone.compareAndSet(false, true)) return
                main.post { onDone(result) }
            }
            // 通道卡住也不能把通话挂死：10 秒没结果先明说；
            // 胶囊最迟 18 秒恢复，通道线程真结束也会恢复
            main.postDelayed({
                finish(Result(error =
                    "当前屏没截到：截屏通道超时，检查根/Shizuku/无障碍授权"),
                    restoreNow = false)
            }, 10_000L)
            main.postDelayed({ restoreOnce() }, 18_000L)
            AppExecutors.launch("call-screen") {
                if (ChannelPolicy.bestShellChannel() == null &&
                    ApAccessibilityService.instance == null) {
                    ChannelPolicy.tryRestoreRoot(ctx)
                }
                val svc = ApAccessibilityService.instance
                val text = cleanScreenText(runCatching {
                    svc?.screenText().orEmpty()
                }.getOrDefault(emptyList()))
                val pkg = ApAccessibilityService.lastPackage
                // 通道健康记忆：根/Shizuku 刚截失败且无障碍可用时，
                // 本轮直接走无障碍，不在卡死通道上再耗一轮超时；
                // 冷却 10 分钟后自动再试根/Shizuku，成功即恢复优先
                val preferA11y = svc != null &&
                    Build.VERSION.SDK_INT >= 30 &&
                    ChannelHealthLogic.preferAccessibility(
                        ChannelHealth.lastFailAt(ctx, "shot_shell"),
                        ChannelHealth.lastOkAt(ctx, "shot_shell"),
                        ChannelHealth.lastFailAt(ctx, "shot_a11y"),
                        ChannelHealth.lastOkAt(ctx, "shot_a11y"),
                        System.currentTimeMillis())
                val shellAvailable =
                    ChannelPolicy.bestShellChannel() != null
                val shot = if (preferA11y) null else runCatching {
                    ChannelPolicy.captureScreenPng(
                        timeoutSec = ShellTimeouts.CALL_SCREENSHOT_SEC)
                }.onFailure { AppLog.log("通话看屏",
                    "根/Shizuku 截屏异常：" + it.javaClass.simpleName) }
                    .getOrNull()
                if (shot != null) {
                    val uri = pngToJpegDataUri(shot.second)
                    if (uri.isNotEmpty()) {
                        ChannelHealth.record(ctx, "shot_shell", true)
                        finish(Result(uri, text, pkg, shot.first.label))
                        return@launch
                    }
                }
                if (!preferA11y && shellAvailable) ChannelHealth.record(
                    ctx, "shot_shell", false,
                    if (shot == null) "截屏无数据/超时" else "图片解码失败")
                // 根/Shizuku 截不到再走无障碍截图（Android 11+），
                // 回调在主线程，拿到图再压缩回传。
                if (svc != null && Build.VERSION.SDK_INT >= 30) {
                    main.post {
                        runCatching {
                            svc.takeScreenshot(0, ctx.mainExecutor,
                                object : AccessibilityService
                                    .TakeScreenshotCallback {
                                    override fun onSuccess(
                                        result: AccessibilityService
                                            .ScreenshotResult) {
                                        val bmp = runCatching {
                                            Bitmap.wrapHardwareBuffer(
                                                result.hardwareBuffer,
                                                result.colorSpace)
                                                ?.copy(Bitmap.Config.ARGB_8888,
                                                    false)
                                        }.getOrNull()
                                        runCatching {
                                            result.hardwareBuffer.close()
                                        }.onFailure { AppLog.swallowed("CallScreenCapture", it) }
                                        AppExecutors.launch(
                                            "call-screen-jpeg") {
                                            val uri = bmp?.let {
                                                bitmapToJpegDataUri(it)
                                            }.orEmpty()
                                            ChannelHealth.record(ctx,
                                                "shot_a11y",
                                                uri.isNotEmpty(),
                                                if (uri.isEmpty())
                                                    "截图转图失败" else "")
                                            if (uri.isNotEmpty() ||
                                                text.isNotBlank()) {
                                                finish(Result(uri, text, pkg,
                                                    Channel.ACCESSIBILITY.label))
                                            } else {
                                                finish(Result(error =
                                                    "当前屏没截到：系统拒绝截图，" +
                                                        "检查根/Shizuku/无障碍授权"))
                                            }
                                        }
                                    }

                                    override fun onFailure(errorCode: Int) {
                                        ChannelHealth.record(ctx, "shot_a11y",
                                            false, "系统拒绝截图 code=$errorCode")
                                        if (text.isNotBlank()) {
                                            finish(Result(screenText = text,
                                                packageName = pkg,
                                                channelLabel =
                                                    Channel.ACCESSIBILITY.label))
                                        } else {
                                            finish(Result(error =
                                                "当前屏没截到：系统拒绝截图，" +
                                                    "检查根/Shizuku/无障碍授权"))
                                        }
                                    }
                                })
                        }.onFailure {
                            if (text.isNotBlank()) {
                                finish(Result(screenText = text,
                                    packageName = pkg,
                                    channelLabel = Channel.ACCESSIBILITY.label))
                            } else {
                                finish(Result(error =
                                    "当前屏没截到：没有可用通道，根、Shizuku、" +
                                        "无障碍任一去设置→权限开启"))
                            }
                        }
                    }
                } else if (text.isNotBlank()) {
                    finish(Result(screenText = text, packageName = pkg,
                        channelLabel = Channel.ACCESSIBILITY.label))
                } else {
                    finish(Result(error =
                        "当前屏没截到：没有可用通道，根、Shizuku、无障碍任一" +
                            "去设置→权限开启"))
                }
            }
        }
    }

    /** 屏幕文字清洗：去重、去掉自家通话胶囊文案、限长，模型看的是对方页面。 */
    private fun cleanScreenText(lines: List<String>): String {
        val own = listOf("看屏开", "看屏关", "挂断", "通话中",
            "听你说", "正在看当前屏", "Aperio")
        return lines.map { it.trim() }
            .filter { it.isNotEmpty() }
            .filter { line -> own.none { it == line } }
            .distinct()
            .joinToString("\n")
            .take(3000)
    }

    /** PNG 采样解码到约 1440 宽再压 JPEG：小字看得清，太大自动降档。 */
    private fun pngToJpegDataUri(bytes: ByteArray): String {
        val bmp = runCatching {
            val bounds = BitmapFactory.Options()
                .apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= 1440) sample *= 2
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
                BitmapFactory.Options().apply { inSampleSize = sample })
        }.getOrNull() ?: return ""
        return bitmapToJpegDataUri(bmp)
    }

    private fun bitmapToJpegDataUri(src: Bitmap): String {
        var bmp = src
        try {
            if (bmp.width > 1440) {
                val h = (bmp.height * 1440f / bmp.width).roundToInt()
                    .coerceAtLeast(1)
                val scaled = Bitmap.createScaledBitmap(bmp, 1440, h, true)
                if (scaled !== bmp) {
                    runCatching { bmp.recycle() }.onFailure { AppLog.swallowed("CallScreenCapture", it) }
                    bmp = scaled
                }
            }
            // 先 80 质量保小字；成品超约 900KB 就降质量/缩宽，
            // 上传和模型处理都不拖，通话等得起
            var quality = 80
            while (true) {
                val out = ByteArrayOutputStream()
                if (!bmp.compress(Bitmap.CompressFormat.JPEG, quality, out))
                    return ""
                val bytes = out.toByteArray()
                if (bytes.size <= 900 * 1024 || quality <= 55) {
                    val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                    return "data:image/jpeg;base64,$b64"
                }
                quality -= 12
                if (quality < 68 && bmp.width > 1080) {
                    val h = (bmp.height * 1080f / bmp.width).roundToInt()
                        .coerceAtLeast(1)
                    val scaled = Bitmap.createScaledBitmap(bmp, 1080, h, true)
                    if (scaled !== bmp) {
                        runCatching { bmp.recycle() }.onFailure { AppLog.swallowed("CallScreenCapture", it) }
                        bmp = scaled
                    }
                }
            }
        } catch (apErr: Exception) { AppLog.swallowed("CallScreenCapture", apErr);
            return ""
        } finally {
            runCatching { if (!bmp.isRecycled) bmp.recycle() }.onFailure { AppLog.swallowed("CallScreenCapture", it) }
        }
    }
}
