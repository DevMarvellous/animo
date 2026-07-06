package com.animo.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint

/**
 * Flattens an ordered stack of layer bitmaps (index 0 = bottom, drawn first)
 * into a target bitmap, honoring per-layer opacity and visibility.
 *
 * Used by merge-down now; playback, onion skins, and thumbnails build on it
 * in Phase 5. Pure CPU canvas work — safe off the main thread as long as the
 * source bitmaps are not being drawn into concurrently.
 */
object FrameCompositor {

    class LayerSource(val bitmap: Bitmap, val opacity: Float, val visible: Boolean)

    fun composite(target: Bitmap, layers: List<LayerSource>) {
        target.eraseColor(Color.TRANSPARENT)
        val canvas = Canvas(target)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        for (layer in layers) {
            if (!layer.visible || layer.opacity <= 0f) continue
            paint.alpha = (layer.opacity * 255f + 0.5f).toInt().coerceIn(0, 255)
            canvas.drawBitmap(layer.bitmap, 0f, 0f, paint)
        }
    }
}
