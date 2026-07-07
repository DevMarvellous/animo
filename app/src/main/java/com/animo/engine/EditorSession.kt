package com.animo.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.Rect
import android.graphics.RectF
import com.animo.canvas.BrushSettings
import com.animo.canvas.OnionRender
import com.animo.data.CelCodec
import com.animo.data.ProjectStore
import com.animo.data.model.AudioInfo
import com.animo.data.model.Frame
import com.animo.data.model.Layer
import com.animo.data.model.Project
import com.animo.data.model.celKey
import java.io.File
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
 * the ACTIVE frame, the active layer/frame, dirty tracking, structural ops
 * (layers AND frames), thumbnails, onion-skin baking, and debounced autosave.
 * The DrawingView renders this state but never owns it.
 *
 * Layer order: project.layers index 0 = BOTTOM. [slots] is always
 * index-aligned with project.layers and always represents [activeFrameId].
 *
 * Cel ownership: a missing cels-map entry means a transparent cel. Duplicated
 * frames SHARE celIds; [ensureOwnCel] splits a shared (or absent) cel into a
 * fresh celId right before the first stroke lands on it (copy-on-write).
 */
class EditorSession(
    private val store: ProjectStore,
    initial: Project
) {
    var project: Project = initial
        private set

    var activeLayerId: String = ""
        private set

    var activeFrameId: String = ""
        private set

    val undoManager = UndoManager()

    /** One live layer of the active frame. celId "" = no cel allocated yet. */
    private class LayerSlot(
        val layerId: String,
        var celId: String,
        var bitmap: Bitmap,
        var dirty: Boolean = false
    )

    // Index-aligned with project.layers (0 = bottom); cels of slotsFrameId.
    private val slots = mutableListOf<LayerSlot>()
    private var slotsFrameId: String = ""

    @Volatile
    private var manifestDirty = false

    // Serializes structural ops, frame switches, undo/redo, and saves.
    private val opMutex = Mutex()

    // Never cancelled: saves must complete even while the UI is being torn down.
    private val saveScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var debounceJob: Job? = null

    // Thumbnail cache: frameId -> (content version it was rendered at, bitmap).
    private val frameVersions = HashMap<String, Int>()
    private val thumbCache = HashMap<String, Pair<Int, Bitmap>>()

    /** Bitmaps aligned with project.layers (index 0 = bottom). */
    fun layerBitmaps(): List<Bitmap> = slots.map { it.bitmap }

    fun activeLayerIndex(): Int = project.layers.indexOfFirst { it.id == activeLayerId }

    fun activeFrameIndex(): Int = project.frames.indexOfFirst { it.id == activeFrameId }

    fun maxLayers(): Int = MemoryBudget.maxLayers(project.width, project.height)

    /** Bumped whenever a frame's visible content may have changed. */
    fun frameVersion(frameId: String): Int = frameVersions[frameId] ?: 0

    /** Loads the cel bitmaps for every layer of the first frame. */
    suspend fun load() {
        // Re-read the manifest: the browser's copy may be stale.
        project = store.load(project.id) ?: project

        // Crash backstop: collect cel files no undo history can reference.
        store.deleteOrphanCels(project)

        activeFrameId = project.frames.first().id
        activeLayerId = project.layers.last().id
        loadSlots()
    }

    fun selectLayer(layerId: String) {
        if (project.layers.any { it.id == layerId }) activeLayerId = layerId
    }

    suspend fun selectFrame(frameId: String): Unit = opMutex.withLock {
        selectFrameLocked(frameId)
    }

    private suspend fun selectFrameLocked(frameId: String) {
        if (frameId == activeFrameId) return
        if (project.frames.none { it.id == frameId }) return
        saveNowLocked()
        activeFrameId = frameId
        loadSlots()
    }

    /**
     * (Re)builds [slots] for the active frame. Reuses live slots (keeping
     * unsaved stroke content and dirty flags) when the frame is unchanged and
     * the slot's celId still matches; everything else reloads from disk.
     */
    private suspend fun loadSlots() {
        val target = project
        val reusable =
            if (slotsFrameId == activeFrameId) slots.associateBy { it.layerId }
            else emptyMap()
        val newSlots = withContext(Dispatchers.IO) {
            target.layers.map { layer ->
                val celId = target.cels[celKey(layer.id, activeFrameId)] ?: ""
                val existing = reusable[layer.id]
                if (existing != null && existing.celId == celId) {
                    existing
                } else {
                    val bitmap = (if (celId.isEmpty()) null
                    else CelCodec.load(store.celFile(target.id, celId)))
                        ?: Bitmap.createBitmap(
                            target.width, target.height, Bitmap.Config.ARGB_8888
                        )
                    LayerSlot(layer.id, celId, bitmap)
                }
            }
        }
        // Dropped bitmaps are left to GC — the DrawingView may still blit them.
        slots.clear()
        slots.addAll(newSlots)
        slotsFrameId = activeFrameId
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

        ensureOwnCel(slot)
        undoManager.recordStroke(slot.layerId, activeFrameId, slot.bitmap, rect)
        Canvas(slot.bitmap).drawPath(path, brush.buildCommitPaint())
        slot.dirty = true
        bumpFrameVersion(activeFrameId)
        markDirty()
    }

    /**
     * Copy-on-write: gives the active-frame cel of [slot] its own celId when
     * it is absent or shared with a duplicated frame, recording a structural
     * undo entry. For the shared case the (flushed — sharing always starts at
     * duplicateFrame, which flushes) cel file is copied under the new id
     * immediately so redo can reload it; the file is tiny, so the synchronous
     * copy on the main thread is acceptable.
     */
    private fun ensureOwnCel(slot: LayerSlot) {
        val key = celKey(slot.layerId, activeFrameId)
        val celId = project.cels[key]
        val shared = celId != null && project.cels.any { it.key != key && it.value == celId }
        if (celId != null && !shared) return

        val before = project
        val newCelId = UUID.randomUUID().toString()
        val created = mutableListOf<File>()
        if (celId != null) {
            val src = store.celFile(project.id, celId)
            if (src.exists()) {
                val dst = store.celFile(project.id, newCelId)
                src.copyTo(dst, overwrite = true)
                created.add(dst)
            }
        }
        val after = before.copy(
            cels = before.cels + (key to newCelId),
            modifiedAt = System.currentTimeMillis()
        )
        slot.celId = newCelId
        project = after
        undoManager.recordStructural(before, after, created = created)
        manifestDirty = true
    }

    /** Undoes the last change; returns true if anything changed. */
    suspend fun undo(): Boolean = opMutex.withLock {
        val top = undoManager.peekUndo()
        if (top is UndoManager.UndoEntry.Stroke && top.frameId != activeFrameId) {
            selectFrameLocked(top.frameId)
            if (top.frameId != activeFrameId) return@withLock false
        }
        applyUndoResult(undoManager.undo { id -> slots.firstOrNull { it.layerId == id }?.bitmap })
    }

    /** Redoes the last undone change; returns true if anything changed. */
    suspend fun redo(): Boolean = opMutex.withLock {
        val top = undoManager.peekRedo()
        if (top is UndoManager.UndoEntry.Stroke && top.frameId != activeFrameId) {
            selectFrameLocked(top.frameId)
            if (top.frameId != activeFrameId) return@withLock false
        }
        applyUndoResult(undoManager.redo { id -> slots.firstOrNull { it.layerId == id }?.bitmap })
    }

    private suspend fun applyUndoResult(result: UndoManager.UndoResult?): Boolean =
        when (result) {
            null -> false
            is UndoManager.UndoResult.StrokeRestored -> {
                slots.firstOrNull { it.layerId == result.layerId }?.dirty = true
                bumpFrameVersion(activeFrameId)
                markDirty()
                true
            }
            is UndoManager.UndoResult.ProjectRestored -> {
                applyProject(result.project)
                true
            }
        }

    // ── Structural layer operations ─────────────────────────────────────

    /**
     * Adds a blank layer above the active one and makes it active. No cel is
     * allocated — an absent cel key is transparent on every frame; the first
     * stroke allocates one. Returns false at the soft layer cap.
     */
    suspend fun addLayer(): Boolean = opMutex.withLock {
        if (project.layers.size >= maxLayers()) return@withLock false
        val before = project

        val newLayer = Layer(id = UUID.randomUUID().toString(), name = nextLayerName())
        val insertAt = (activeIndexOrLast() + 1).coerceAtMost(project.layers.size)
        val layers = project.layers.toMutableList().apply { add(insertAt, newLayer) }
        val after = before.copy(layers = layers, modifiedAt = System.currentTimeMillis())

        val bitmap = Bitmap.createBitmap(project.width, project.height, Bitmap.Config.ARGB_8888)
        slots.add(insertAt, LayerSlot(newLayer.id, "", bitmap))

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
        val after = before.copy(
            layers = before.layers.filterNot { it.id == layerId },
            cels = before.cels - removedKeys.toSet(),
            modifiedAt = System.currentTimeMillis()
        )
        val orphaned = orphanedCelFiles(before, after)

        // Do NOT recycle the dropped bitmap — the DrawingView may still hold
        // it until the UI pushes a fresh render list; GC handles ~4 MB.
        slots.removeAll { it.layerId == layerId }
        project = after
        if (activeLayerId == layerId) {
            activeLayerId = after.layers[(index - 1).coerceAtLeast(0)].id
        }
        bumpAllFrameVersions()
        undoManager.recordStructural(before, after, orphaned = orphaned)
        store.save(project)
    }

    /**
     * Merges a layer into the one below it on EVERY frame, baking both
     * opacities into the pixels (the merged layer keeps the lower layer's
     * id/name/visibility and gets opacity 1). Hidden content is merged too.
     */
    suspend fun mergeDown(layerId: String): Unit = opMutex.withLock {
        val srcIndex = project.layers.indexOfFirst { it.id == layerId }
        if (srcIndex <= 0) return@withLock

        saveNowLocked()
        val before = project
        val src = before.layers[srcIndex]
        val dst = before.layers[srcIndex - 1]

        // Frames duplicated from each other share cel pairs — memoize on the
        // (src,dst) celId pair so the merged result stays shared too.
        val mergedByPair = HashMap<Pair<String?, String?>, String>()
        val created = mutableListOf<File>()
        var cels = before.cels
        withContext(Dispatchers.Default) {
            for (frame in before.frames) {
                val srcCelId = before.cels[celKey(src.id, frame.id)]
                val dstKey = celKey(dst.id, frame.id)
                val dstCelId = before.cels[dstKey]
                // Nothing to bake: no source drawing and dst pixels already final.
                if (srcCelId == null && (dstCelId == null || dst.opacity >= 1f)) continue
                val newCelId = mergedByPair.getOrPut(srcCelId to dstCelId) {
                    val id = UUID.randomUUID().toString()
                    val target = Bitmap.createBitmap(
                        before.width, before.height, Bitmap.Config.ARGB_8888
                    )
                    val sources = mutableListOf<FrameCompositor.LayerSource>()
                    val dstBmp = dstCelId?.let { CelCodec.load(store.celFile(before.id, it)) }
                    if (dstBmp != null) {
                        sources.add(FrameCompositor.LayerSource(dstBmp, dst.opacity, true))
                    }
                    val srcBmp = srcCelId?.let { CelCodec.load(store.celFile(before.id, it)) }
                    if (srcBmp != null) {
                        sources.add(FrameCompositor.LayerSource(srcBmp, src.opacity, true))
                    }
                    FrameCompositor.composite(target, sources)
                    val file = store.celFile(before.id, id)
                    CelCodec.save(target, file)
                    created.add(file)
                    dstBmp?.recycle()
                    srcBmp?.recycle()
                    target.recycle()
                    id
                }
                cels = cels - celKey(src.id, frame.id) + (dstKey to newCelId)
            }
        }

        val after = before.copy(
            layers = before.layers
                .filterNot { it.id == src.id }
                .map { if (it.id == dst.id) it.copy(opacity = 1f) else it },
            cels = cels,
            modifiedAt = System.currentTimeMillis()
        )
        val orphaned = orphanedCelFiles(before, after)

        project = after
        if (activeLayerId == src.id) activeLayerId = dst.id
        loadSlots()
        bumpAllFrameVersions()
        undoManager.recordStructural(before, after, orphaned = orphaned, created = created)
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
        bumpAllFrameVersions()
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
        bumpAllFrameVersions()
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
        bumpAllFrameVersions()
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

    // ── Structural frame operations ─────────────────────────────────────

    /** Inserts a blank frame after the active one and makes it active. */
    suspend fun addFrame(): Unit = opMutex.withLock {
        saveNowLocked()
        val before = project
        val newFrame = Frame(id = UUID.randomUUID().toString())
        val insertAt = activeFrameIndex().coerceAtLeast(0) + 1
        val frames = before.frames.toMutableList().apply { add(insertAt, newFrame) }
        val after = before.copy(frames = frames, modifiedAt = System.currentTimeMillis())
        project = after
        activeFrameId = newFrame.id
        loadSlots()
        undoManager.recordStructural(before, after)
        store.save(project)
    }

    /**
     * Duplicates the given frames in timeline order (cels SHARED —
     * copy-on-write splits them on first edit), inserting the copies as one
     * block after the last selected frame; the last copy becomes active.
     * Stroke-undo entries of the sources are dropped: undoing them would
     * mutate the now-shared cels. One structural undo entry for the batch.
     */
    suspend fun duplicateFrames(frameIds: Collection<String>): Unit = opMutex.withLock {
        val ids = frameIds.toSet()
        val sources = project.frames.filter { it.id in ids }
        if (sources.isEmpty()) return@withLock

        saveNowLocked()
        val before = project
        var cels = before.cels
        val copies = sources.map { src ->
            val copy = Frame(id = UUID.randomUUID().toString(), exposure = src.exposure)
            for (layer in before.layers) {
                before.cels[celKey(layer.id, src.id)]?.let {
                    cels = cels + (celKey(layer.id, copy.id) to it)
                }
            }
            undoManager.dropFrameStrokes(src.id)
            copy
        }
        val insertAt = before.frames.indexOfLast { it.id in ids } + 1
        val frames = before.frames.toMutableList().apply { addAll(insertAt, copies) }
        val after = before.copy(
            frames = frames,
            cels = cels,
            modifiedAt = System.currentTimeMillis()
        )
        project = after
        activeFrameId = copies.last().id
        loadSlots()
        undoManager.recordStructural(before, after)
        store.save(project)
    }

    /**
     * Deletes the given frames (refused if nothing — or everything — would
     * remain). One structural undo entry for the whole batch.
     */
    suspend fun deleteFrames(frameIds: Collection<String>): Unit = opMutex.withLock {
        val ids = frameIds.toSet()
        val remaining = project.frames.filterNot { it.id in ids }
        if (remaining.isEmpty() || remaining.size == project.frames.size) return@withLock

        saveNowLocked()
        val before = project
        val removedKeys = before.frames
            .filter { it.id in ids }
            .flatMap { f -> before.layers.map { celKey(it.id, f.id) } }
        val after = before.copy(
            frames = remaining,
            cels = before.cels - removedKeys.toSet(),
            modifiedAt = System.currentTimeMillis()
        )
        val orphaned = orphanedCelFiles(before, after)

        ids.forEach { undoManager.dropFrameStrokes(it) }
        val oldIndex = activeFrameIndex()
        project = after
        if (activeFrameId !in remaining.map { it.id }) {
            activeFrameId = after.frames[oldIndex.coerceIn(0, after.frames.size - 1)].id
            loadSlots()
        }
        undoManager.recordStructural(before, after, orphaned = orphaned)
        store.save(project)
    }

    /** Reorders frames to [newOrderIds]. Manifest-only. */
    suspend fun reorderFrames(newOrderIds: List<String>): Unit = opMutex.withLock {
        val byId = project.frames.associateBy { it.id }
        if (newOrderIds.size != byId.size || !newOrderIds.all { it in byId }) return@withLock
        if (newOrderIds == project.frames.map { it.id }) return@withLock

        val before = project
        val after = before.copy(
            frames = newOrderIds.map { byId.getValue(it) },
            modifiedAt = System.currentTimeMillis()
        )
        project = after
        undoManager.recordStructural(before, after)
        store.save(project)
    }

    /** Sets a frame's exposure (how many timeline slots it holds). Undoable. */
    suspend fun setExposure(frameId: String, exposure: Int): Unit = opMutex.withLock {
        val exp = exposure.coerceIn(1, 99)
        val before = project
        val after = before.copy(
            frames = before.frames.map { if (it.id == frameId) it.copy(exposure = exp) else it },
            modifiedAt = System.currentTimeMillis()
        )
        if (after.frames == before.frames) return@withLock
        project = after
        undoManager.recordStructural(before, after)
        store.save(project)
    }

    // ── Audio ───────────────────────────────────────────────────────────

    /** Records imported audio metadata (files already written by the importer). */
    suspend fun setAudio(info: AudioInfo?): Unit = opMutex.withLock {
        project = project.copy(audio = info, modifiedAt = System.currentTimeMillis())
        store.save(project)
    }

    suspend fun removeAudio() {
        setAudio(null)
        store.deleteAudioFiles(project.id)
    }

    // ── Thumbnails & onion skins ────────────────────────────────────────

    /**
     * Composited thumbnail of a frame at [heightPx], white paper background.
     * Cached per frame content version. The returned bitmap is owned by the
     * cache — never recycle it.
     */
    suspend fun thumbnail(frameId: String, heightPx: Int): Bitmap? {
        val version = frameVersion(frameId)
        thumbCache[frameId]?.let { (v, bmp) -> if (v == version) return bmp }
        val p = project
        if (p.frames.none { it.id == frameId }) return null
        val h = heightPx.coerceAtLeast(16)
        val w = (p.width.toLong() * h / p.height).toInt().coerceAtLeast(16)
        val scale = h.toFloat() / p.height

        val bmp = if (frameId == activeFrameId && slotsFrameId == frameId) {
            // Live slots mutate on the main thread — composite there.
            withContext(Dispatchers.Main) {
                val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(b)
                canvas.drawColor(Color.WHITE)
                canvas.scale(scale, scale)
                val paint = Paint(Paint.FILTER_BITMAP_FLAG)
                for ((i, layer) in p.layers.withIndex()) {
                    if (!layer.visible || layer.opacity <= 0f) continue
                    val slot = slots.getOrNull(i) ?: continue
                    paint.alpha = (layer.opacity * 255f + 0.5f).toInt().coerceIn(0, 255)
                    canvas.drawBitmap(slot.bitmap, 0f, 0f, paint)
                }
                b
            }
        } else {
            withContext(Dispatchers.IO) {
                val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(b)
                canvas.drawColor(Color.WHITE)
                canvas.scale(scale, scale)
                val paint = Paint(Paint.FILTER_BITMAP_FLAG)
                for (layer in p.layers) {
                    if (!layer.visible || layer.opacity <= 0f) continue
                    val celId = p.cels[celKey(layer.id, frameId)] ?: continue
                    val cel = CelCodec.load(store.celFile(p.id, celId)) ?: continue
                    paint.alpha = (layer.opacity * 255f + 0.5f).toInt().coerceIn(0, 255)
                    canvas.drawBitmap(cel, 0f, 0f, paint)
                    cel.recycle()
                }
                b
            }
        }
        thumbCache[frameId] = version to bmp
        return bmp
    }

    /**
     * Bakes tinted half-res onion-skin bitmaps for the frames around the
     * active one (prev = red, next = green; alpha falls off with distance).
     * Reads flushed cels from disk — neighbors are never dirty, because only
     * the active frame is editable and switching frames flushes.
     */
    suspend fun buildOnionSkins(
        prevCount: Int,
        nextCount: Int,
        baseAlpha: Float
    ): List<OnionRender> = withContext(Dispatchers.IO) {
        val p = project
        val idx = p.frames.indexOfFirst { it.id == activeFrameId }
        if (idx < 0) return@withContext emptyList()
        val result = mutableListOf<OnionRender>()
        for (step in 1..prevCount) {
            val f = p.frames.getOrNull(idx - step) ?: break
            bakeOnionFrame(p, f.id, PREV_TINT)?.let {
                result.add(OnionRender(it, baseAlpha / step))
            }
        }
        for (step in 1..nextCount) {
            val f = p.frames.getOrNull(idx + step) ?: break
            bakeOnionFrame(p, f.id, NEXT_TINT)?.let {
                result.add(OnionRender(it, baseAlpha / step))
            }
        }
        result
    }

    private fun bakeOnionFrame(p: Project, frameId: String, tint: Int): Bitmap? {
        val w = (p.width / 2).coerceAtLeast(1)
        val h = (p.height / 2).coerceAtLeast(1)
        var bmp: Bitmap? = null
        var canvas: Canvas? = null
        var paint: Paint? = null
        for (layer in p.layers) {
            if (!layer.visible) continue
            val celId = p.cels[celKey(layer.id, frameId)] ?: continue
            val cel = CelCodec.load(store.celFile(p.id, celId)) ?: continue
            if (bmp == null) {
                bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                canvas = Canvas(bmp)
                canvas.scale(w.toFloat() / p.width, h.toFloat() / p.height)
                // SRC_IN: keep the artwork's alpha, replace its color — the
                // neighbor shows as a colored silhouette of its lines.
                paint = Paint(Paint.FILTER_BITMAP_FLAG)
                paint.colorFilter = PorterDuffColorFilter(tint, PorterDuff.Mode.SRC_IN)
            }
            canvas?.drawBitmap(cel, 0f, 0f, paint)
            cel.recycle()
        }
        return bmp
    }

    private fun bumpFrameVersion(frameId: String) {
        frameVersions[frameId] = (frameVersions[frameId] ?: 0) + 1
    }

    /** Structural ops can affect every frame's composite — invalidate all. */
    private fun bumpAllFrameVersions() {
        val ids = project.frames.map { it.id }.toSet()
        thumbCache.keys.retainAll(ids)
        frameVersions.keys.retainAll(ids)
        for (id in ids) bumpFrameVersion(id)
    }

    /** onTrimMemory hook: drops every cache that can be rebuilt on demand. */
    fun trimCaches() {
        thumbCache.clear()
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

    /** Fire-and-forget save for lifecycle edges (back, onStop, dispose). */
    fun saveAsync() {
        debounceJob?.cancel()
        saveScope.launch { opMutex.withLock { saveNowLocked() } }
    }

    /** Blocking flush — exports and playback need the disk to be current. */
    suspend fun flush(): Unit = opMutex.withLock { saveNowLocked() }

    /**
     * Restores a structural-undo project snapshot. [loadSlots] reuses live
     * bitmaps for layers whose cel is unchanged (keeps newer stroke entries
     * valid) and reloads the rest from disk.
     */
    private suspend fun applyProject(target: Project) {
        val oldFrameIndex = project.frames.indexOfFirst { it.id == activeFrameId }
        val oldLayerIndex = project.layers.indexOfFirst { it.id == activeLayerId }
        project = target
        if (target.frames.none { it.id == activeFrameId }) {
            activeFrameId = target.frames[
                oldFrameIndex.coerceIn(0, target.frames.size - 1)
            ].id
        }
        if (target.layers.none { it.id == activeLayerId }) {
            activeLayerId = target.layers[
                oldLayerIndex.coerceIn(0, target.layers.size - 1)
            ].id
        }
        loadSlots()
        bumpAllFrameVersions()
        manifestDirty = true
        markDirty()
    }

    /** Must be called with [opMutex] held. */
    private suspend fun saveNowLocked() {
        val dirtySlots = slots.filter { it.dirty && it.celId.isNotEmpty() }
        if (dirtySlots.isEmpty() && !manifestDirty) return
        manifestDirty = false

        // Snapshot on the main thread so we never compress a bitmap that is
        // being drawn into at the same moment.
        val snapshots: List<Pair<String, Bitmap>> = withContext(Dispatchers.Main) {
            dirtySlots.map { slot ->
                slot.dirty = false
                slot.celId to slot.bitmap.copy(Bitmap.Config.ARGB_8888, false)
            }
        }
        withContext(Dispatchers.IO) {
            for ((celId, snapshot) in snapshots) {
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

    /** Cel files referenced by [before] but by nothing in [after]. */
    private fun orphanedCelFiles(before: Project, after: Project): List<File> =
        (before.cels.values.toSet() - after.cels.values.toSet())
            .map { store.celFile(before.id, it) }

    private companion object {
        const val AUTOSAVE_DEBOUNCE_MS = 2000L
        const val PREV_TINT = 0xFFE05555.toInt()
        const val NEXT_TINT = 0xFF3FA65C.toInt()
    }
}
