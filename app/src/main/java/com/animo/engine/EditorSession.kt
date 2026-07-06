package com.animo.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import com.animo.canvas.BrushSettings
import com.animo.data.CelCodec
import com.animo.data.ProjectStore
import com.animo.data.model.Layer
import com.animo.data.model.Project
import com.animo.data.model.celKey
import java.util.UUID
import kotlin.math.ceil
import kotlin.math.floor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Holds the live editing state for one open project: per-layer bitmaps for
 * the active frame, the active layer, dirty tracking, structural layer ops,
 * and debounced autosave. The DrawingView renders this state but never owns
 * it — the session survives view recreation.
 *
 * Layer order: project.layers index 0 = BOTTOM (drawn first). [slots] is
 * always index-aligned with project.layers.
 *
 * Phase 4 scope: all layers of the single frame. Phase 5 grows this into the
 * full layers × frames cel grid.
 */
class EditorSession(
    private val store: ProjectStore,
    initial: Project
) {
    var project: Project = initial
        private set

    var activeLayerId: String = ""
        private set

    val undoManager = UndoManager()

    /** One live layer: its identity, backing cel, bitmap, and dirty flag. */
    private class LayerSlot(
        val layerId: String,
        var celId: String,
        var bitmap: Bitmap,
        var dirty: Boolean = false
    )

    // Index-aligned with project.layers (0 = bottom).
    private val slots = mutableListOf<LayerSlot>()

    @Volatile
    private var manifestDirty = false

    // Serializes structural ops, undo/redo, and saves against each other.
    private val opMutex = Mutex()

    // Never cancelled: saves must complete even while the UI is being torn down.
    private val saveScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var debounceJob: Job? = null

    /** Bitmaps aligned with project.layers (index 0 = bottom). */
    fun layerBitmaps(): List<Bitmap> = slots.map { it.bitmap }

    fun activeLayerIndex(): Int = project.layers.indexOfFirst { it.id == activeLayerId }

    fun maxLayers(): Int = MemoryBudget.maxLayers(project.width, project.height)

    /** Loads (or creates) the cel bitmaps for every layer of the first frame. */
    suspend fun load(): Unit = withContext(Dispatchers.IO) {
        // Re-read the manifest: the browser's copy may be stale.
        project = store.load(project.id) ?: project

        // Crash backstop: collect cel files no undo history can reference.
        store.deleteOrphanCels(project)

        val frame = project.frames.first()
        var cels = project.cels
        slots.clear()
        for (layer in project.layers) {
            val key = celKey(layer.id, frame.id)
            val existing = cels[key]
            val celId = existing ?: UUID.randomUUID().toString()
            val bitmap = CelCodec.load(store.celFile(project.id, celId))
                ?: Bitmap.createBitmap(project.width, project.height, Bitmap.Config.ARGB_8888)
            if (existing == null) cels = cels + (key to celId)
            slots.add(LayerSlot(layer.id, celId, bitmap))
        }
        if (cels !== project.cels) {
            project = project.copy(cels = cels)
            store.save(project)
        }
        // Topmost layer is the natural drawing layer.
        activeLayerId = project.layers.last().id
    }

    fun selectLayer(layerId: String) {
        if (project.layers.any { it.id == layerId }) activeLayerId = layerId
    }

    /**
     * Rasterizes a finished stroke into the active layer bitmap, recording
     * the affected region for undo first. Runs on the main thread (strokes
     * are committed from touch handling).
     */
    fun commitStroke(path: Path, brush: BrushSettings) {
        val slot = slots.firstOrNull { it.layerId == activeLayerId } ?: return
        val bounds = RectF()
        path.computeBounds(bounds, true)
        val pad = brush.strokeWidthPx() / 2f + 2f
        val rect = Rect(
            floor(bounds.left - pad).toInt(),
            floor(bounds.top - pad).toInt(),
            ceil(bounds.right + pad).toInt(),
            ceil(bounds.bottom + pad).toInt()
        )
        if (!rect.intersect(0, 0, slot.bitmap.width, slot.bitmap.height)) return

        undoManager.recordStroke(slot.layerId, slot.bitmap, rect)
        Canvas(slot.bitmap).drawPath(path, brush.buildCommitPaint())
        slot.dirty = true
        markDirty()
    }

    /** Undoes the last change; returns true if anything changed. */
    suspend fun undo(): Boolean = opMutex.withLock {
        when (val result = undoManager.undo { id -> slots.firstOrNull { it.layerId == id }?.bitmap }) {
            null -> false
            is UndoManager.UndoResult.StrokeRestored -> {
                slots.firstOrNull { it.layerId == result.layerId }?.dirty = true
                markDirty()
                true
            }
            is UndoManager.UndoResult.ProjectRestored -> {
                applyProject(result.project)
                true
            }
        }
    }

    /** Redoes the last undone change; returns true if anything changed. */
    suspend fun redo(): Boolean = opMutex.withLock {
        when (val result = undoManager.redo { id -> slots.firstOrNull { it.layerId == id }?.bitmap }) {
            null -> false
            is UndoManager.UndoResult.StrokeRestored -> {
                slots.firstOrNull { it.layerId == result.layerId }?.dirty = true
                markDirty()
                true
            }
            is UndoManager.UndoResult.ProjectRestored -> {
                applyProject(result.project)
                true
            }
        }
    }

    // ── Structural layer operations ─────────────────────────────────────

    /**
     * Adds a blank layer above the active one and makes it active.
     * Returns false at the soft layer cap.
     */
    suspend fun addLayer(): Boolean = opMutex.withLock {
        if (project.layers.size >= maxLayers()) return@withLock false
        val before = project
        val frame = project.frames.first()

        val newLayer = Layer(id = UUID.randomUUID().toString(), name = nextLayerName())
        val insertAt = (activeIndexOrLast() + 1).coerceAtMost(project.layers.size)
        val newCelId = UUID.randomUUID().toString()

        val layers = project.layers.toMutableList().apply { add(insertAt, newLayer) }
        val after = before.copy(
            layers = layers,
            cels = before.cels + (celKey(newLayer.id, frame.id) to newCelId),
            modifiedAt = System.currentTimeMillis()
        )
        // Blank bitmap ↔ missing cel file are equivalent (CelCodec.load falls
        // back to blank), so the slot starts clean and undo round-trips.
        val bitmap = Bitmap.createBitmap(project.width, project.height, Bitmap.Config.ARGB_8888)
        slots.add(insertAt, LayerSlot(newLayer.id, newCelId, bitmap))

        project = after
        activeLayerId = newLayer.id
        undoManager.recordStructural(before, after)
        store.save(project)
        true
    }

    /** Deletes a layer (refused when it is the last one). */
    suspend fun deleteLayer(layerId: String): Unit = opMutex.withLock {
        if (project.layers.size <= 1) return@withLock
        val index = project.layers.indexOfFirst { it.id == layerId }
        if (index < 0) return@withLock

        // Disk must match memory before the manifest snapshot is taken:
        // undo restores this layer by reloading its cel files.
        saveNowLocked()
        val before = project

        val removedKeys = project.frames.map { celKey(layerId, it.id) }
        val orphaned = removedKeys.mapNotNull { key ->
            before.cels[key]?.let { store.celFile(project.id, it) }
        }
        val after = before.copy(
            layers = before.layers.filterNot { it.id == layerId },
            cels = before.cels - removedKeys.toSet(),
            modifiedAt = System.currentTimeMillis()
        )

        // Do NOT recycle the dropped bitmap — the DrawingView may still hold
        // it until the UI pushes a fresh render list; GC handles ~4 MB.
        slots.removeAll { it.layerId == layerId }
        project = after
        if (activeLayerId == layerId) {
            activeLayerId = after.layers[(index - 1).coerceAtLeast(0)].id
        }
        undoManager.recordStructural(before, after, orphaned = orphaned)
        store.save(project)
    }

    /**
     * Merges a layer into the one below it, baking both opacities into the
     * pixels (the merged layer keeps the lower layer's id/name/visibility
     * and gets opacity 1). Hidden content is merged too — merge combines
     * drawings, it does not flatten what is currently on screen.
     */
    suspend fun mergeDown(layerId: String): Unit = opMutex.withLock {
        val srcIndex = project.layers.indexOfFirst { it.id == layerId }
        if (srcIndex <= 0) return@withLock
        val dstIndex = srcIndex - 1

        saveNowLocked()
        val before = project
        val src = before.layers[srcIndex]
        val dst = before.layers[dstIndex]
        val srcSlot = slots[srcIndex]
        val dstSlot = slots[dstIndex]
        val frame = before.frames.first()

        val merged = withContext(Dispatchers.Default) {
            val target = Bitmap.createBitmap(project.width, project.height, Bitmap.Config.ARGB_8888)
            FrameCompositor.composite(
                target,
                listOf(
                    FrameCompositor.LayerSource(dstSlot.bitmap, dst.opacity, true),
                    FrameCompositor.LayerSource(srcSlot.bitmap, src.opacity, true)
                )
            )
            target
        }

        // Copy-on-write: the result gets a NEW celId so both source cels stay
        // on disk for undo. Written immediately — redo must be able to reload it.
        val newCelId = UUID.randomUUID().toString()
        val newCelFile = store.celFile(project.id, newCelId)
        withContext(Dispatchers.IO) { CelCodec.save(merged, newCelFile) }

        val srcKeys = before.frames.map { celKey(src.id, it.id) }
        val dstKey = celKey(dst.id, frame.id)
        val orphaned = (srcKeys.mapNotNull { before.cels[it] } + listOfNotNull(before.cels[dstKey]))
            .map { store.celFile(project.id, it) }

        val after = before.copy(
            layers = before.layers
                .filterNot { it.id == src.id }
                .map { if (it.id == dst.id) it.copy(opacity = 1f) else it },
            cels = before.cels - srcKeys.toSet() + (dstKey to newCelId),
            modifiedAt = System.currentTimeMillis()
        )

        dstSlot.bitmap = merged
        dstSlot.celId = newCelId
        dstSlot.dirty = false
        slots.removeAt(srcIndex)
        project = after
        if (activeLayerId == src.id) activeLayerId = dst.id
        undoManager.recordStructural(before, after, orphaned = orphaned, created = listOf(newCelFile))
        store.save(project)
    }

    /** Reorders layers to [newOrderIds] (storage order, index 0 = bottom). */
    suspend fun reorderLayers(newOrderIds: List<String>): Unit = opMutex.withLock {
        val byId = project.layers.associateBy { it.id }
        if (newOrderIds.size != byId.size || !newOrderIds.all { it in byId }) return@withLock
        if (newOrderIds == project.layers.map { it.id }) return@withLock

        val before = project
        val after = before.copy(
            layers = newOrderIds.map { byId.getValue(it) },
            modifiedAt = System.currentTimeMillis()
        )
        val slotById = slots.associateBy { it.layerId }
        slots.clear()
        newOrderIds.forEach { slots.add(slotById.getValue(it)) }
        project = after
        undoManager.recordStructural(before, after)
        store.save(project)
    }

    /** Toggles layer visibility (undoable, manifest-only). */
    fun setLayerVisibility(layerId: String, visible: Boolean) {
        val before = project
        val after = before.copy(
            layers = before.layers.map { if (it.id == layerId) it.copy(visible = visible) else it },
            modifiedAt = System.currentTimeMillis()
        )
        if (after.layers == before.layers) return
        project = after
        undoManager.recordStructural(before, after)
        manifestDirty = true
        markDirty()
    }

    /** Live opacity during a slider drag: no undo entry, saved by debounce. */
    fun setLayerOpacityLive(layerId: String, value: Float) {
        project = project.copy(
            layers = project.layers.map { if (it.id == layerId) it.copy(opacity = value) else it }
        )
        manifestDirty = true
        markDirty()
    }

    /** One undo entry per completed opacity gesture. */
    fun commitOpacityChange(layerId: String, startValue: Float, endValue: Float) {
        if (startValue == endValue) return
        val current = project
        val before = current.copy(
            layers = current.layers.map { if (it.id == layerId) it.copy(opacity = startValue) else it }
        )
        val after = current.copy(
            layers = current.layers.map { if (it.id == layerId) it.copy(opacity = endValue) else it },
            modifiedAt = System.currentTimeMillis()
        )
        project = after
        undoManager.recordStructural(before, after)
        manifestDirty = true
        markDirty()
    }

    /** Renames a layer. Deliberately NOT undoable — trivially re-editable. */
    fun renameLayer(layerId: String, name: String) {
        if (name.isBlank()) return
        project = project.copy(
            layers = project.layers.map { if (it.id == layerId) it.copy(name = name) else it },
            modifiedAt = System.currentTimeMillis()
        )
        manifestDirty = true
        markDirty()
    }

    // ── Persistence ─────────────────────────────────────────────────────

    /** Call after every edit: schedules a debounced autosave. */
    fun markDirty() {
        debounceJob?.cancel()
        debounceJob = saveScope.launch {
            delay(AUTOSAVE_DEBOUNCE_MS)
            opMutex.withLock { saveNowLocked() }
        }
    }

    /** Fire-and-forget save for lifecycle edges (back, screen dispose). */
    fun saveAsync() {
        debounceJob?.cancel()
        saveScope.launch { opMutex.withLock { saveNowLocked() } }
    }

    /**
     * Restores a structural-undo project snapshot: reuses live bitmaps for
     * layers whose cel is unchanged (keeps newer stroke entries valid),
     * reloads from disk when the cel changed (merge) or the layer returns
     * from deletion.
     */
    private suspend fun applyProject(target: Project) {
        val frame = target.frames.first()
        val oldSlots = slots.associateBy { it.layerId }
        val newSlots = withContext(Dispatchers.IO) {
            target.layers.map { layer ->
                val celId = target.cels[celKey(layer.id, frame.id)]
                    ?: UUID.randomUUID().toString()
                val existing = oldSlots[layer.id]
                if (existing != null && existing.celId == celId) {
                    existing
                } else {
                    val bitmap = CelCodec.load(store.celFile(target.id, celId))
                        ?: Bitmap.createBitmap(
                            target.width, target.height, Bitmap.Config.ARGB_8888
                        )
                    LayerSlot(layer.id, celId, bitmap)
                }
            }
        }
        // Old bitmaps that fell out are left to GC — never recycled, the
        // DrawingView may still reference them until the next render push.
        val oldActiveIndex = project.layers.indexOfFirst { it.id == activeLayerId }
        slots.clear()
        slots.addAll(newSlots)
        project = target
        if (project.layers.none { it.id == activeLayerId }) {
            activeLayerId = project.layers[
                oldActiveIndex.coerceIn(0, project.layers.size - 1)
            ].id
        }
        manifestDirty = true
        markDirty()
    }

    /** Must be called with [opMutex] held. */
    private suspend fun saveNowLocked() {
        val dirtySlots = slots.filter { it.dirty }
        if (dirtySlots.isEmpty() && !manifestDirty) return
        manifestDirty = false

        // Snapshot on the main thread so we never compress a bitmap that is
        // being drawn into at the same moment.
        val snapshots: List<Triple<String, String, Bitmap>> = withContext(Dispatchers.Main) {
            dirtySlots.map { slot ->
                slot.dirty = false
                Triple(slot.layerId, slot.celId, slot.bitmap.copy(Bitmap.Config.ARGB_8888, false))
            }
        }
        withContext(Dispatchers.IO) {
            for ((_, celId, snapshot) in snapshots) {
                try {
                    CelCodec.save(snapshot, store.celFile(project.id, celId))
                } finally {
                    snapshot.recycle()
                }
            }
        }
        project = project.copy(modifiedAt = System.currentTimeMillis())
        store.save(project)
    }

    private fun activeIndexOrLast(): Int {
        val idx = project.layers.indexOfFirst { it.id == activeLayerId }
        return if (idx >= 0) idx else project.layers.size - 1
    }

    /** "Layer N" where N is one past the highest existing numeric suffix. */
    private fun nextLayerName(): String {
        val max = project.layers.mapNotNull { layer ->
            layer.name.removePrefix("Layer ").toIntOrNull()
        }.maxOrNull() ?: project.layers.size
        return "Layer ${max + 1}"
    }

    private companion object {
        const val AUTOSAVE_DEBOUNCE_MS = 2000L
    }
}
