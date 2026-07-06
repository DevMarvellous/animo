package com.animo.data.model

import kotlinx.serialization.Serializable

/**
 * Serializable project manifest, persisted as project.json.
 * schemaVersion guards future format migrations — bump it whenever the
 * on-disk shape changes and add a migration in Migrations.kt.
 */
@Serializable
data class Project(
    val id: String,
    val name: String,
    val width: Int,
    val height: Int,
    val fps: Int,
    val createdAt: Long,
    val modifiedAt: Long,
    val schemaVersion: Int = 1,
    val layers: List<Layer> = emptyList(),
    val frames: List<Frame> = emptyList(),
    // Cel lookup: "layerId:frameId" -> celId. Absent key = empty/transparent cel.
    // Duplicated frames share celIds (copy-on-write on first edit).
    val cels: Map<String, String> = emptyMap(),
    // Single imported audio track (Phase 9), null = none. PCM + waveform live
    // in the project's audio/ dir; this is just the metadata.
    val audio: AudioInfo? = null
)

@Serializable
data class AudioInfo(
    val fileName: String,
    val sampleRate: Int,
    val channels: Int,
    val durationMs: Long
)

/**
 * Cel-map key for [Project.cels]. The single source of truth for the
 * "layerId:frameId" format — never build the string inline elsewhere.
 */
fun celKey(layerId: String, frameId: String): String = "$layerId:$frameId"

@Serializable
data class Layer(
    val id: String,
    val name: String,
    val opacity: Float = 1f,
    val visible: Boolean = true
)

@Serializable
data class Frame(
    val id: String,
    /** Exposure = how many timeline slots this drawing holds for. */
    val exposure: Int = 1
)

/** Canvas size presets offered at project creation, tuned for 2 GB devices. */
enum class CanvasPreset(val label: String, val width: Int, val height: Int, val heavy: Boolean) {
    FAST("Fast · 960×540", 960, 540, false),
    STANDARD("Standard · 1280×720", 1280, 720, false),
    FULL_HD("Full HD · 1920×1080", 1920, 1080, true)
}
