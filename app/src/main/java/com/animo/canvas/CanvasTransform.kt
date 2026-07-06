package com.animo.canvas

import android.graphics.Matrix
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.min

/**
 * The view transform (pan/zoom/rotate) between canvas coordinates and screen
 * coordinates. Pure math — no Android View dependencies beyond Matrix.
 */
class CanvasTransform {

    val matrix = Matrix()
    private val inverse = Matrix()

    /** Cumulative zoom factor, tracked so we can clamp it. */
    var scale = 1f
        private set

    fun fitInto(viewW: Float, viewH: Float, contentW: Float, contentH: Float, padding: Float = 48f) {
        if (viewW <= 0 || viewH <= 0 || contentW <= 0 || contentH <= 0) return
        val s = min((viewW - 2 * padding) / contentW, (viewH - 2 * padding) / contentH)
        matrix.reset()
        matrix.postScale(s, s)
        matrix.postTranslate((viewW - contentW * s) / 2f, (viewH - contentH * s) / 2f)
        scale = s
    }

    /**
     * Applies a two-finger gesture step given previous and current positions
     * of both pointers (screen coords): translation by midpoint delta, scale
     * by distance ratio, rotation by angle delta — all around the midpoint.
     */
    fun applyGesture(
        px1: Float, py1: Float, px2: Float, py2: Float,
        x1: Float, y1: Float, x2: Float, y2: Float
    ) {
        val prevMidX = (px1 + px2) / 2f
        val prevMidY = (py1 + py2) / 2f
        val midX = (x1 + x2) / 2f
        val midY = (y1 + y2) / 2f

        val prevDist = hypot(px2 - px1, py2 - py1)
        val dist = hypot(x2 - x1, y2 - y1)
        var factor = if (prevDist > 10f && dist > 10f) dist / prevDist else 1f
        val newScale = (scale * factor).coerceIn(MIN_SCALE, MAX_SCALE)
        factor = newScale / scale

        val prevAngle = atan2(py2 - py1, px2 - px1)
        val angle = atan2(y2 - y1, x2 - x1)
        val rotDeg = Math.toDegrees((angle - prevAngle).toDouble()).toFloat()

        matrix.postTranslate(midX - prevMidX, midY - prevMidY)
        matrix.postScale(factor, factor, midX, midY)
        matrix.postRotate(rotDeg, midX, midY)
        scale = newScale
    }

    /** Maps a screen point to canvas coordinates into [out] (size 2). */
    fun screenToCanvas(x: Float, y: Float, out: FloatArray) {
        matrix.invert(inverse)
        out[0] = x
        out[1] = y
        inverse.mapPoints(out)
    }

    private companion object {
        const val MIN_SCALE = 0.05f
        const val MAX_SCALE = 40f
    }
}
