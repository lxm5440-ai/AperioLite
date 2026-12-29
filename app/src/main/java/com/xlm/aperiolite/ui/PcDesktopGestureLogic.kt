package com.xlm.aperiolite.ui

import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Coordinate mapping for the PC remote desktop after pinch zoom and pan.
 * The image is first fitted (ContentScale.Fit), then transformed around
 * the viewport center; inverse-transform touch points before mapping.
 */
internal object PcDesktopGestureLogic {
    fun mapPoint(
        x: Float, y: Float,
        viewWidth: Int, viewHeight: Int,
        imageWidth: Int, imageHeight: Int,
        zoom: Float, panX: Float, panY: Float
    ): Pair<Int, Int>? {
        if (viewWidth <= 0 || viewHeight <= 0 ||
            imageWidth <= 0 || imageHeight <= 0) return null
        val safeZoom = zoom.coerceIn(1f, 5f)
        val cx = viewWidth / 2f
        val cy = viewHeight / 2f
        val sourceX = (x - cx - panX) / safeZoom + cx
        val sourceY = (y - cy - panY) / safeZoom + cy
        val fit = min(viewWidth.toFloat() / imageWidth,
            viewHeight.toFloat() / imageHeight)
        val drawW = imageWidth * fit
        val drawH = imageHeight * fit
        val left = (viewWidth - drawW) / 2f
        val top = (viewHeight - drawH) / 2f

        // Transform arithmetic can move an exact image-edge coordinate a
        // fraction of a pixel outside the fitted bounds. Accept only this
        // sub-pixel rounding error, then clamp to the actual image rectangle.
        val edgeTolerance = 0.5f
        if (sourceX < left - edgeTolerance ||
            sourceX > left + drawW + edgeTolerance ||
            sourceY < top - edgeTolerance ||
            sourceY > top + drawH + edgeTolerance) return null
        val boundedX = sourceX.coerceIn(left, left + drawW)
        val boundedY = sourceY.coerceIn(top, top + drawH)
        return Pair(
            (((boundedX - left) / drawW) * 10000).roundToInt().coerceIn(0, 10000),
            (((boundedY - top) / drawH) * 10000).roundToInt().coerceIn(0, 10000)
        )
    }

    fun clampPan(
        panX: Float, panY: Float, zoom: Float,
        viewWidth: Int, viewHeight: Int,
        imageWidth: Int, imageHeight: Int
    ): Pair<Float, Float> {
        if (zoom <= 1f || viewWidth <= 0 || viewHeight <= 0 ||
            imageWidth <= 0 || imageHeight <= 0) return 0f to 0f
        val fit = min(viewWidth.toFloat() / imageWidth,
            viewHeight.toFloat() / imageHeight)
        val maxX = ((imageWidth * fit * zoom) - viewWidth).coerceAtLeast(0f) / 2f
        val maxY = ((imageHeight * fit * zoom) - viewHeight).coerceAtLeast(0f) / 2f
        return panX.coerceIn(-maxX, maxX) to panY.coerceIn(-maxY, maxY)
    }
}
