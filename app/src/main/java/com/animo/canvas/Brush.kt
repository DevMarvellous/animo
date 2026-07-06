package com.animo.canvas

import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode

enum class BrushType(val label: String) {
    PENCIL("Pencil"),
    PEN("Pen"),
    MARKER("Marker"),
    ERASER("Eraser")
}

/**
 * Immutable brush configuration. size is the base diameter in canvas pixels;
 * opacity is 0..1. Each brush type maps these to its own feel.
 */
data class BrushSettings(
    val type: BrushType = BrushType.PENCIL,
    val size: Float = 6f,
    val opacity: Float = 1f,
    val color: Int = 0xFF1A1A1A.toInt()
) {
    /** Effective stroke width — markers and erasers are naturally broader. */
    fun strokeWidthPx(): Float = when (type) {
        BrushType.PENCIL -> size
        BrushType.PEN -> size * 1.3f
        BrushType.MARKER -> size * 2.4f
        BrushType.ERASER -> size * 2.0f
    }

    /** Paint used to rasterize the committed stroke into the layer bitmap. */
    fun buildCommitPaint(): Paint = basePaint().also { p ->
        when (type) {
            BrushType.PENCIL -> p.alpha = (215 * opacity).toInt()
            BrushType.PEN -> p.alpha = (255 * opacity).toInt()
            // A single drawPath with alpha stays uniform even where the
            // stroke crosses itself — exactly the marker build-up feel.
            BrushType.MARKER -> p.alpha = (115 * opacity).toInt()
            BrushType.ERASER -> {
                p.alpha = 255
                p.xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
            }
        }
    }

    /**
     * Paint for the live stroke overlay while the finger is down. The eraser
     * can't preview CLEAR on an overlay, so it shows a translucent highlight
     * of what will be removed on finger-up.
     */
    fun buildPreviewPaint(): Paint = basePaint().also { p ->
        when (type) {
            BrushType.PENCIL -> p.alpha = (215 * opacity).toInt()
            BrushType.PEN -> p.alpha = (255 * opacity).toInt()
            BrushType.MARKER -> p.alpha = (115 * opacity).toInt()
            BrushType.ERASER -> p.color = 0x59FF6E6E
        }
    }

    private fun basePaint(): Paint {
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.style = Paint.Style.STROKE
        p.strokeCap = Paint.Cap.ROUND
        p.strokeJoin = Paint.Join.ROUND
        p.strokeWidth = strokeWidthPx()
        p.color = color
        return p
    }
}
