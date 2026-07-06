package com.animo.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import com.animo.data.model.Project
import java.io.File

/**
 * Undo/redo over two kinds of entries:
 *
 * - [UndoEntry.Stroke]: bounded-region bitmap snapshot of one layer. Before a
 *   stroke commits, the affected sub-rectangle is copied; undo blits it back
 *   (capturing the current region first so redo works). These count toward
 *   the [maxBytes] budget.
 *
 * - [UndoEntry.Structural]: whole-project snapshot for layer add/delete/
 *   reorder/merge/visibility/opacity. Because Project is a small immutable
 *   value and cel files are lossless on disk, the entry is just the
 *   before/after manifests plus DEFERRED file deletion: cel files destroyed
 *   by the op stay on disk until the entry drops off the undo stack (the op
 *   is then permanent), and files created by the op (merge results) are
 *   deleted when the entry drops off the redo stack (the op never happened).
 *   Costs ~0 bytes of RAM; counts only toward [maxSteps].
 *
 * Memory is bounded by [maxBytes]/[maxSteps]; oldest entries are evicted.
 * Orphan files left behind by a crash are collected at next session load
 * (ProjectStore.deleteOrphanCels).
 */
class UndoManager(
    private val maxBytes: Long = 24L * 1024 * 1024,
    private val maxSteps: Int = 40
) {
    sealed class UndoEntry {
        class Stroke(
            val layerId: String,
            val frameId: String,
            val rect: Rect,
            val pixels: Bitmap
        ) : UndoEntry() {
            val bytes: Long get() = pixels.allocationByteCount.toLong()
        }

        class Structural(
            val before: Project,
            val after: Project,
            /** Cel files referenced by [before] but not [after] (deleted/merged-away). */
            val orphanedCelFiles: List<File>,
            /** Cel files referenced by [after] but not [before] (merge results). */
            val createdCelFiles: List<File>
        ) : UndoEntry()
    }

    sealed class UndoResult {
        class StrokeRestored(val layerId: String, val rect: Rect) : UndoResult()
        class ProjectRestored(val project: Project) : UndoResult()
    }

    private val undoStack = ArrayDeque<UndoEntry>()
    private val redoStack = ArrayDeque<UndoEntry>()
    private var undoBytes = 0L

    // SRC (not SRC_OVER): restored pixels must overwrite alpha exactly,
    // otherwise undoing an eraser stroke could not bring pixels back.
    private val blitPaint = Paint().apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC)
    }

    fun canUndo(): Boolean = undoStack.isNotEmpty()
    fun canRedo(): Boolean = redoStack.isNotEmpty()

    /**
     * Next entry to be undone/redone, without popping it. The session peeks
     * so it can switch to a stroke's frame before applying the entry.
     */
    fun peekUndo(): UndoEntry? = undoStack.lastOrNull()
    fun peekRedo(): UndoEntry? = redoStack.lastOrNull()

    /** Call BEFORE mutating [layer] within [dirty]. Clears the redo stack. */
    fun recordStroke(layerId: String, frameId: String, layer: Bitmap, dirty: Rect) {
        val rect = clamp(dirty, layer) ?: return
        val copy = Bitmap.createBitmap(layer, rect.left, rect.top, rect.width(), rect.height())
        undoStack.addLast(UndoEntry.Stroke(layerId, frameId, rect, copy))
        undoBytes += copy.allocationByteCount
        clearRedo()
        evict()
    }

    /**
     * Drops all stroke entries for [frameId] from both stacks (structural
     * entries survive — they are self-contained manifests). Called when a
     * frame's bitmaps stop being restorable: the frame was deleted, or its
     * cels became shared by a duplicate (undoing a stroke would then mutate
     * the shared cel and change the duplicate too).
     */
    fun dropFrameStrokes(frameId: String) {
        val keptUndo = undoStack.filter { entry ->
            if (entry is UndoEntry.Stroke && entry.frameId == frameId) {
                undoBytes -= entry.bytes
                entry.pixels.recycle()
                false
            } else true
        }
        undoStack.clear()
        undoStack.addAll(keptUndo)
        val keptRedo = redoStack.filter { entry ->
            if (entry is UndoEntry.Stroke && entry.frameId == frameId) {
                entry.pixels.recycle()
                false
            } else true
        }
        redoStack.clear()
        redoStack.addAll(keptRedo)
    }

    /**
     * Records a completed structural op. [before]/[after] must both already
     * be consistent with the cel files on disk (flush dirty bitmaps first).
     * Clears the redo stack.
     */
    fun recordStructural(
        before: Project,
        after: Project,
        orphaned: List<File> = emptyList(),
        created: List<File> = emptyList()
    ) {
        undoStack.addLast(UndoEntry.Structural(before, after, orphaned, created))
        clearRedo()
        evict()
    }

    /**
     * Undoes the most recent entry. [resolveLayer] maps a layerId to its
     * live bitmap; a stroke whose layer no longer resolves is dropped
     * defensively (returns null — caller may simply try again).
     */
    fun undo(resolveLayer: (String) -> Bitmap?): UndoResult? {
        val entry = undoStack.removeLastOrNull() ?: return null
        return when (entry) {
            is UndoEntry.Stroke -> {
                undoBytes -= entry.bytes
                val layer = resolveLayer(entry.layerId)
                if (layer == null) {
                    entry.pixels.recycle()
                    null
                } else {
                    val current = copyRegion(layer, entry.rect)
                    redoStack.addLast(
                        UndoEntry.Stroke(entry.layerId, entry.frameId, entry.rect, current)
                    )
                    blit(layer, entry)
                    UndoResult.StrokeRestored(entry.layerId, entry.rect)
                }
            }
            is UndoEntry.Structural -> {
                // Symmetric: the entry moves between stacks unchanged.
                redoStack.addLast(entry)
                UndoResult.ProjectRestored(entry.before)
            }
        }
    }

    /** Re-applies the most recently undone entry. */
    fun redo(resolveLayer: (String) -> Bitmap?): UndoResult? {
        val entry = redoStack.removeLastOrNull() ?: return null
        return when (entry) {
            is UndoEntry.Stroke -> {
                val layer = resolveLayer(entry.layerId)
                if (layer == null) {
                    entry.pixels.recycle()
                    null
                } else {
                    val current = copyRegion(layer, entry.rect)
                    undoStack.addLast(
                        UndoEntry.Stroke(entry.layerId, entry.frameId, entry.rect, current)
                    )
                    undoBytes += current.allocationByteCount
                    blit(layer, entry)
                    evict()
                    UndoResult.StrokeRestored(entry.layerId, entry.rect)
                }
            }
            is UndoEntry.Structural -> {
                undoStack.addLast(entry)
                evict()
                UndoResult.ProjectRestored(entry.after)
            }
        }
    }

    fun clear() {
        while (true) {
            val entry = undoStack.removeFirstOrNull() ?: break
            dropFromUndo(entry)
        }
        undoBytes = 0
        clearRedo()
    }

    private fun copyRegion(layer: Bitmap, rect: Rect): Bitmap =
        Bitmap.createBitmap(layer, rect.left, rect.top, rect.width(), rect.height())

    private fun blit(layer: Bitmap, entry: UndoEntry.Stroke) {
        Canvas(layer).drawBitmap(
            entry.pixels, entry.rect.left.toFloat(), entry.rect.top.toFloat(), blitPaint
        )
        entry.pixels.recycle()
    }

    /** Entry falls off the undo stack: the op is permanent — orphans die. */
    private fun dropFromUndo(entry: UndoEntry) {
        when (entry) {
            is UndoEntry.Stroke -> entry.pixels.recycle()
            is UndoEntry.Structural -> entry.orphanedCelFiles.forEach { it.delete() }
        }
    }

    /** Entry falls off the redo stack: the op never happened — its outputs die. */
    private fun clearRedo() {
        while (true) {
            val entry = redoStack.removeFirstOrNull() ?: break
            when (entry) {
                is UndoEntry.Stroke -> entry.pixels.recycle()
                is UndoEntry.Structural -> entry.createdCelFiles.forEach { it.delete() }
            }
        }
    }

    private fun evict() {
        while (undoStack.size > maxSteps || (undoBytes > maxBytes && undoStack.size > 1)) {
            val evicted = undoStack.removeFirstOrNull() ?: break
            if (evicted is UndoEntry.Stroke) undoBytes -= evicted.bytes
            dropFromUndo(evicted)
        }
    }

    private fun clamp(dirty: Rect, layer: Bitmap): Rect? {
        val r = Rect(dirty)
        if (!r.intersect(0, 0, layer.width, layer.height)) return null
        return if (r.isEmpty) null else r
    }
}
