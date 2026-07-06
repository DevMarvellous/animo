package com.animo.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect

/**
 * Undo/redo via bounded-region bitmap snapshots: before each stroke commits,
 * the affected sub-rectangle of the layer is copied. Undo blits it back
 * (capturing the current region first so redo works). Memory is bounded by
 * [maxBytes]/[maxSteps]; oldest entries are evicted. Disk spill lands in the
 * reliability phase.
 */
class UndoManager(
    private val maxBytes: Long = 24L * 1024 * 1024,
    private val maxSteps: Int = 40
) {
    private class Entry(val rect: Rect, val pixels: Bitmap) {
        val bytes: Long get() = pixels.allocationByteCount.toLong()
    }

    private val undoStack = ArrayDeque<Entry>()
    private val redoStack = ArrayDeque<Entry>()
    private var undoBytes = 0L

    // SRC (not SRC_OVER): restored pixels must overwrite alpha exactly,
    // otherwise undoing an eraser stroke could not bring pixels back.
    private val blitPaint = Paint().apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC)
    }

    fun canUndo(): Boolean = undoStack.isNotEmpty()
    fun canRedo(): Boolean = redoStack.isNotEmpty()

    /** Call BEFORE mutating [layer] within [dirty]. Clears the redo stack. */
    fun recordPreStroke(layer: Bitmap, dirty: Rect) {
        val rect = clamp(dirty, layer) ?: return
        val copy = Bitmap.createBitmap(layer, rect.left, rect.top, rect.width(), rect.height())
        undoStack.addLast(Entry(rect, copy))
        undoBytes += copy.allocationByteCount
        clearRedo()
        evict()
    }

    /** Restores the most recent snapshot. Returns the changed rect, or null. */
    fun undo(layer: Bitmap): Rect? {
        val entry = undoStack.removeLastOrNull() ?: return null
        undoBytes -= entry.bytes
        val current = Bitmap.createBitmap(
            layer, entry.rect.left, entry.rect.top, entry.rect.width(), entry.rect.height()
        )
        redoStack.addLast(Entry(entry.rect, current))
        blit(layer, entry)
        return entry.rect
    }

    /** Re-applies the most recently undone change. Returns the rect, or null. */
    fun redo(layer: Bitmap): Rect? {
        val entry = redoStack.removeLastOrNull() ?: return null
        val current = Bitmap.createBitmap(
            layer, entry.rect.left, entry.rect.top, entry.rect.width(), entry.rect.height()
        )
        undoStack.addLast(Entry(entry.rect, current))
        undoBytes += current.allocationByteCount
        blit(layer, entry)
        evict()
        return entry.rect
    }

    fun clear() {
        undoStack.forEach { it.pixels.recycle() }
        undoStack.clear()
        undoBytes = 0
        clearRedo()
    }

    private fun blit(layer: Bitmap, entry: Entry) {
        Canvas(layer).drawBitmap(entry.pixels, entry.rect.left.toFloat(), entry.rect.top.toFloat(), blitPaint)
        entry.pixels.recycle()
    }

    private fun clearRedo() {
        redoStack.forEach { it.pixels.recycle() }
        redoStack.clear()
    }

    private fun evict() {
        while (undoStack.size > maxSteps || (undoBytes > maxBytes && undoStack.size > 1)) {
            val evicted = undoStack.removeFirstOrNull() ?: break
            undoBytes -= evicted.bytes
            evicted.pixels.recycle()
        }
    }

    private fun clamp(dirty: Rect, layer: Bitmap): Rect? {
        val r = Rect(dirty)
        if (!r.intersect(0, 0, layer.width, layer.height)) return null
        return if (r.isEmpty) null else r
    }
}
