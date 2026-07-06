package com.animo.export

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import com.animo.data.CelCodec
import com.animo.data.ProjectStore
import com.animo.data.model.Project
import com.animo.data.model.celKey

/**
 * Composites project frames at export resolution onto white paper. Pure CPU
 * work — call from a background dispatcher. Cels are read from disk, so the
 * session must be flushed before exporting.
 */
object FrameRenderer {

    /** Output size with the longest side capped at [maxSide] (0 = native). */
    fun outputSize(project: Project, maxSide: Int): Pair<Int, Int> {
        val w = project.width
        val h = project.height
        val longest = maxOf(w, h)
        if (maxSide <= 0 || longest <= maxSide) return w to h
        val scale = maxSide.toFloat() / longest
        return (w * scale).toInt().coerceAtLeast(16) to
            (h * scale).toInt().coerceAtLeast(16)
    }

    fun render(
        store: ProjectStore,
        project: Project,
        frameId: String,
        outW: Int,
        outH: Int
    ): Bitmap {
        val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.WHITE)
        canvas.scale(outW.toFloat() / project.width, outH.toFloat() / project.height)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        for (layer in project.layers) {
            if (!layer.visible || layer.opacity <= 0f) continue
            val celId = project.cels[celKey(layer.id, frameId)] ?: continue
            val cel = CelCodec.load(store.celFile(project.id, celId)) ?: continue
            paint.alpha = (layer.opacity * 255f + 0.5f).toInt().coerceIn(0, 255)
            canvas.drawBitmap(cel, 0f, 0f, paint)
            cel.recycle()
        }
        return bmp
    }
}
