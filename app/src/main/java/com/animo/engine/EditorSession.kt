package com.animo.engine

import android.graphics.Bitmap
import com.animo.data.CelCodec
import com.animo.data.ProjectStore
import com.animo.data.model.Project
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Holds the live editing state for one open project: the active layer
 * bitmap, dirty tracking, and debounced autosave. The DrawingView renders
 * this state but never owns it — the session survives view recreation.
 *
 * Phase 2 scope: single layer, single frame. Grows into the full
 * layers × frames cel grid in later phases.
 */
class EditorSession(
    private val store: ProjectStore,
    initial: Project
) {
    var project: Project = initial
        private set

    lateinit var layerBitmap: Bitmap
        private set

    private lateinit var celId: String

    @Volatile
    private var dirty = false

    // Never cancelled: saves must complete even while the UI is being torn down.
    private val saveScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var debounceJob: Job? = null

    /** Loads (or creates) the cel bitmap for the first layer/frame. */
    suspend fun load(): Unit = withContext(Dispatchers.IO) {
        // Re-read the manifest: the browser's copy may be stale.
        project = store.load(project.id) ?: project

        val layer = project.layers.first()
        val frame = project.frames.first()
        val key = "${layer.id}:${frame.id}"
        val existing = project.cels[key]
        celId = existing ?: UUID.randomUUID().toString()

        layerBitmap = CelCodec.load(store.celFile(project.id, celId))
            ?: Bitmap.createBitmap(project.width, project.height, Bitmap.Config.ARGB_8888)

        if (existing == null) {
            project = project.copy(cels = project.cels + (key to celId))
            store.save(project)
        }
    }

    /** Call after every committed stroke: schedules a debounced autosave. */
    fun markDirty() {
        dirty = true
        debounceJob?.cancel()
        debounceJob = saveScope.launch {
            delay(AUTOSAVE_DEBOUNCE_MS)
            saveNow()
        }
    }

    /** Fire-and-forget save for lifecycle edges (back, screen dispose). */
    fun saveAsync() {
        debounceJob?.cancel()
        saveScope.launch { saveNow() }
    }

    private suspend fun saveNow() {
        if (!dirty) return
        dirty = false
        // Snapshot on the main thread so we never compress a bitmap that is
        // being drawn into at the same moment.
        val snapshot = withContext(Dispatchers.Main) {
            layerBitmap.copy(Bitmap.Config.ARGB_8888, false)
        }
        try {
            CelCodec.save(snapshot, store.celFile(project.id, celId))
        } finally {
            snapshot.recycle()
        }
        project = project.copy(modifiedAt = System.currentTimeMillis())
        store.save(project)
    }

    private companion object {
        const val AUTOSAVE_DEBOUNCE_MS = 2000L
    }
}
