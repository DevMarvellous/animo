package com.animo.canvas

import android.graphics.Path

/**
 * Builds a smoothed stroke Path incrementally using quadratic midpoint
 * interpolation: each input point becomes a control point and the curve
 * passes through segment midpoints. Cheap and smooth.
 */
class StrokeBuilder {

    val path = Path()
    private var lastX = 0f
    private var lastY = 0f
    private var moved = false

    fun start(x: Float, y: Float) {
        path.moveTo(x, y)
        lastX = x
        lastY = y
    }

    fun add(x: Float, y: Float) {
        val midX = (x + lastX) / 2f
        val midY = (y + lastY) / 2f
        path.quadTo(lastX, lastY, midX, midY)
        lastX = x
        lastY = y
        moved = true
    }

    /** Closes out the path; a stationary tap becomes a dot (round cap). */
    fun finish() {
        if (moved) {
            path.lineTo(lastX, lastY)
        } else {
            path.lineTo(lastX + 0.01f, lastY)
        }
    }
}
