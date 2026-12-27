package com.xlm.aperiolite.ui

import android.graphics.Bitmap
import android.graphics.Color
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * 将单人照片分割为透明前景图，供悬浮光点按真实人物轮廓显示。
 * 分割在后台线程调用；不上传图片，使用随 APK 捆绑的本地模型。
 */
internal object PortraitSilhouette {
    fun extract(source: Bitmap): Bitmap {
        require(source.width >= 256 && source.height >= 256) {
            "人物图片至少需要 256×256"
        }
        val options = SelfieSegmenterOptions.Builder()
            .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE)
            .build()
        val segmenter = Segmentation.getClient(options)
        try {
            val mask = Tasks.await(
                segmenter.process(InputImage.fromBitmap(source, 0)),
                30, TimeUnit.SECONDS
            )
            val width = mask.width
            val height = mask.height
            require(width > 0 && height > 0) { "人物轮廓蒙版为空" }
            val scaled = if (source.width == width && source.height == height)
                source else Bitmap.createScaledBitmap(source, width, height, true)
            try {
                val maskBuffer = mask.buffer.duplicate().order(ByteOrder.nativeOrder())
                maskBuffer.rewind()
                val pixels = IntArray(width * height)
                var foreground = 0
                for (i in pixels.indices) {
                    val probability = maskBuffer.float
                    val alpha = alphaForProbability(probability)
                    val color = scaled.getPixel(i % width, i / width)
                    pixels[i] = Color.argb(alpha, Color.red(color),
                        Color.green(color), Color.blue(color))
                    if (alpha >= 96) foreground++
                }
                require(foreground >= pixels.size / 100) { "没有识别到清晰的人物主体" }
                return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                    .also { it.setPixels(pixels, 0, width, 0, 0, width, height) }
            } finally {
                if (scaled !== source) scaled.recycle()
            }
        } finally {
            segmenter.close()
        }
    }

    internal fun alphaForProbability(probability: Float): Int {
        if (!probability.isFinite()) return 0
        val t = ((probability - 0.28f) / 0.52f).coerceIn(0f, 1f)
        val smooth = t * t * (3f - 2f * t)
        return (smooth * 255f).roundToInt().coerceIn(0, 255)
    }
}
