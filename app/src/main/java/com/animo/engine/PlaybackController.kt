package com.animo.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.Choreographer
import com.animo.audio.PcmAudioPlayer
import com.animo.data.CelCodec
import com.animo.data.ProjectStore
import com.animo.data.model.Project
import com.animo.data.model.celKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Loop playback: a Choreographer callback picks the timeline slot for "now"
 * and shows the precomposited frame from an LRU cache; a single background
 * producer keeps the cache filled ahead of the playhead. With audio, the
 * AudioTrack head position is the master clock (the only drift-proof sync
 * source on a slow device); otherwise the vsync clock drives.
 *
 * Frames are composited at canvas resolution in RGB_565 (playback flattens
 * onto white paper, no alpha needed): 720p ≈ 1.8 MB/frame, 40 MB cache.
 */
class PlaybackController(
    private val store: ProjectStore,
    private val scope: CoroutineScope
) {
    private var project: Project? = null
    private var slotFrameIds: List<String> = emptyList()
    private var startNanos = -1L
    private var running = false
    private var onFrame: ((Bitmap) -> Unit)? = null
    private var audio: PcmAudioPlayer? = null

    // frameId -> composited frame; access-ordered so eviction is LRU.
    private val cache = LinkedHashMap<String, Bitmap>(16, 0.75f, true)
    private var cacheBytes = 0L
    private var producer: Job? = null

    val isPlaying: Boolean get() = running

    private val callback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            val p = project ?: return
            if (startNanos < 0) startNanos = frameTimeNanos
            val seconds = audio?.positionSeconds
                ?: ((frameTimeNanos - startNanos) / 1_000_000_000.0)
            val slotCount = slotFrameIds.size
            val slot = ((seconds * p.fps).toLong() % slotCount).toInt().coerceIn(0, slotCount - 1)
            val frameId = slotFrameIds[slot]
            val bmp = synchronized(cache) { cache[frameId] }
            // Cache miss: keep showing the previous frame; the producer is on it.
            if (bmp != null) onFrame?.invoke(bmp)
            prefetch(slot)
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    /** Starts looping playback. Flush the session first — cels are read from disk. */
    fun start(project: Project, withAudio: Boolean, onFrame: (Bitmap) -> Unit) {
        stop()
        slotFrameIds = project.frames.flatMap { f ->
            List(f.exposure.coerceAtLeast(1)) { f.id }
        }
        if (slotFrameIds.isEmpty()) return
        this.project = project
        this.onFrame = onFrame
        val info = project.audio
        if (withAudio && info != null) {
            val pcm = store.pcmFile(project.id)
            if (pcm.exists()) {
                val loopFrames = slotFrameIds.size.toLong() * info.sampleRate / project.fps
                audio = PcmAudioPlayer(pcm, info.sampleRate, info.channels)
                    .also { it.start(loopFrames) }
            }
        }
        startNanos = -1L
        running = true
        prefetch(0)
        Choreographer.getInstance().postFrameCallback(callback)
    }

    fun stop() {
        running = false
        Choreographer.getInstance().removeFrameCallback(callback)
        audio?.stop()
        audio = null
        producer?.cancel()
        producer = null
        synchronized(cache) {
            // Bitmaps are left to GC — the view may still be showing one.
            cache.clear()
            cacheBytes = 0
        }
        project = null
        onFrame = null
    }

    /** Kicks the producer at the first uncached frame in the lookahead window. */
    private fun prefetch(currentSlot: Int) {
        if (producer?.isActive == true) return
        val p = project ?: return
        val n = slotFrameIds.size
        var missing: String? = null
        for (i in 0 until minOf(LOOKAHEAD_SLOTS, n)) {
            val id = slotFrameIds[(currentSlot + i) % n]
            val hit = synchronized(cache) { cache.containsKey(id) }
            if (!hit) {
                missing = id
                break
            }
        }
        val frameId = missing ?: return
        producer = scope.launch(Dispatchers.Default) {
            val bmp = compositeFrame(p, frameId)
            synchronized(cache) {
                cache[frameId] = bmp
                cacheBytes += bmp.allocationByteCount
                val iter = cache.entries.iterator()
                while (cacheBytes > MAX_CACHE_BYTES && cache.size > 1 && iter.hasNext()) {
                    val e = iter.next()
                    if (e.key == frameId) continue
                    cacheBytes -= e.value.allocationByteCount
                    iter.remove()
                }
            }
        }
    }

    private fun compositeFrame(p: Project, frameId: String): Bitmap {
        val bmp = Bitmap.createBitmap(p.width, p.height, Bitmap.Config.RGB_565)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.WHITE)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        for (layer in p.layers) {
            if (!layer.visible || layer.opacity <= 0f) continue
            val celId = p.cels[celKey(layer.id, frameId)] ?: continue
            val cel = CelCodec.load(store.celFile(p.id, celId)) ?: continue
            paint.alpha = (layer.opacity * 255f + 0.5f).toInt().coerceIn(0, 255)
            canvas.drawBitmap(cel, 0f, 0f, paint)
            cel.recycle()
        }
        return bmp
    }

    private companion object {
        const val MAX_CACHE_BYTES = 40L * 1024 * 1024
        const val LOOKAHEAD_SLOTS = 24
    }
}
