package com.animo.engine

/**
 * Memory-budget arithmetic for the 2 GB target device (TECNO Pop 8).
 *
 * A flat constant, not Runtime.maxMemory(): with a single target device,
 * deterministic behavior beats per-device variance.
 */
object MemoryBudget {

    /**
     * RAM allotted to the active frame's full-res layer bitmaps, out of the
     * ~128 MB total own-bitmap budget. Leaves room for the 24 MB undo budget
     * and the Phase 5 playback/onion-skin caches.
     */
    private const val ACTIVE_FRAME_LAYER_BUDGET_BYTES = 64L * 1024 * 1024

    /**
     * Soft layer cap: clamp(budget / layerBytes, 3, 12) where layerBytes is
     * one ARGB_8888 canvas. 960×540 → 12, 1280×720 → 12, 1920×1080 → 7.
     */
    fun maxLayers(width: Int, height: Int): Int {
        val layerBytes = width.toLong() * height.toLong() * 4L
        return (ACTIVE_FRAME_LAYER_BUDGET_BYTES / layerBytes).toInt().coerceIn(3, 12)
    }
}
