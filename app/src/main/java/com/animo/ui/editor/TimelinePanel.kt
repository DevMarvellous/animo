package com.animo.ui.editor

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.animo.audio.AudioImporter
import com.animo.data.model.Frame

/**
 * Bottom timeline strip: frame thumbnails (cell width grows with exposure),
 * tap to select, long-press drag to reorder, right-edge handle drags
 * exposure, plus playback/onion/audio controls. [frames] is in timeline
 * order; [onReorderCommit] receives the new id order.
 */
@Composable
fun TimelinePanel(
    frames: List<Frame>,
    activeFrameId: String,
    aspect: Float,
    fps: Int,
    playing: Boolean,
    onionEnabled: Boolean,
    hasAudio: Boolean,
    audioPeaks: FloatArray,
    importingAudio: Boolean,
    frameVersion: (String) -> Int,
    loadThumbnail: suspend (String, Int) -> Bitmap?,
    onSelect: (String) -> Unit,
    onAddFrame: () -> Unit,
    onDuplicateFrames: (List<String>) -> Unit,
    onDeleteFrames: (List<String>) -> Unit,
    onExposureCommit: (String, Int) -> Unit,
    onReorderCommit: (List<String>) -> Unit,
    onTogglePlay: () -> Unit,
    onToggleOnion: () -> Unit,
    onOnionSettings: () -> Unit,
    onImportAudio: () -> Unit,
    onRemoveAudio: () -> Unit
) {
    var deleteTargets by remember { mutableStateOf<List<String>?>(null) }

    // Multi-select: in select mode, tapping toggles membership; duplicate and
    // delete then act on the whole selection at once.
    var selectMode by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf(setOf<String>()) }

    fun exitSelectMode() {
        selectMode = false
        selected = emptySet()
    }

    // Drag-reorder state; workingOrder non-null only during a drag.
    var workingOrder by remember { mutableStateOf<List<String>?>(null) }
    var draggingId by remember { mutableStateOf<String?>(null) }
    var dragOffsetX by remember { mutableFloatStateOf(0f) }
    val density = LocalDensity.current

    val framesById = frames.associateBy { it.id }
    val displayOrder = workingOrder ?: frames.map { it.id }
    val activeIndex = frames.indexOfFirst { it.id == activeFrameId }

    fun cellWidthOf(exposure: Int): Dp =
        THUMB_HEIGHT * aspect +
            EXPOSURE_STEP * minOf(exposure - 1, MAX_VISUAL_EXPOSURE_STEPS)

    fun cellWidthPx(id: String?): Float {
        val f = id?.let { framesById[it] } ?: return Float.MAX_VALUE
        return with(density) { (cellWidthOf(f.exposure) + CELL_SPACING).toPx() }
    }

    // First timeline slot of each frame, for the waveform strips.
    val startSlots = remember(frames) {
        val map = HashMap<String, Int>(frames.size)
        var acc = 0
        for (f in frames) {
            map[f.id] = acc
            acc += f.exposure.coerceAtLeast(1)
        }
        map
    }

    Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)) {
        // ── Controls ────────────────────────────────────────────
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (selectMode) {
                TextButton(onClick = { exitSelectMode() }) { Text("✕ Done") }
                TextButton(
                    onClick = {
                        onDuplicateFrames(frames.map { it.id }.filter { it in selected })
                        exitSelectMode()
                    },
                    enabled = selected.isNotEmpty()
                ) { Text("⎘ Dup ${selected.size}") }
                TextButton(
                    onClick = { deleteTargets = frames.map { it.id }.filter { it in selected } },
                    enabled = selected.isNotEmpty() && selected.size < frames.size
                ) { Text("🗑 ${selected.size}") }
                Spacer(modifier = Modifier.weight(1f))
                Text(
                    "Tap frames to select",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                TextButton(onClick = onTogglePlay) {
                    Text(if (playing) "⏹ Stop" else "▶ Play")
                }
                TextButton(onClick = onAddFrame, enabled = !playing) { Text("+ Frame") }
                TextButton(
                    onClick = { onDuplicateFrames(listOf(activeFrameId)) },
                    enabled = !playing
                ) { Text("⎘ Dup") }
                TextButton(
                    onClick = { deleteTargets = listOf(activeFrameId) },
                    enabled = !playing && frames.size > 1
                ) { Text("🗑") }
                TextButton(onClick = { selectMode = true }, enabled = !playing) { Text("☑") }
                TextButton(onClick = onToggleOnion, enabled = !playing) {
                    Text(
                        "🧅 Onion",
                        color = if (onionEnabled) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                TextButton(onClick = onOnionSettings, enabled = onionEnabled && !playing) {
                    Text("⚙")
                }
                if (hasAudio) {
                    TextButton(onClick = onRemoveAudio, enabled = !playing) { Text("♪ ✕") }
                } else {
                    TextButton(onClick = onImportAudio, enabled = !playing && !importingAudio) {
                        Text(if (importingAudio) "♪ …" else "♪ Sound")
                    }
                }
                Spacer(modifier = Modifier.weight(1f))
                Text(
                    "${activeIndex + 1}/${frames.size}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // ── Frame strip ─────────────────────────────────────────
        LazyRow {
            items(displayOrder, key = { it }) { frameId ->
                val frame = framesById[frameId] ?: return@items
                val isDragging = draggingId == frameId
                FrameCell(
                    frame = frame,
                    number = displayOrder.indexOf(frameId) + 1,
                    active = frameId == activeFrameId,
                    checked = selectMode && frameId in selected,
                    aspect = aspect,
                    fps = fps,
                    startSlot = startSlots[frameId] ?: 0,
                    audioPeaks = audioPeaks,
                    version = frameVersion(frameId),
                    enabled = !playing,
                    editEnabled = !playing && !selectMode,
                    loadThumbnail = loadThumbnail,
                    modifier = Modifier
                        .zIndex(if (isDragging) 1f else 0f)
                        .graphicsLayer {
                            translationX = if (isDragging) dragOffsetX else 0f
                        }
                        .then(
                            if (playing || selectMode) Modifier
                            else Modifier.pointerInput(frames) {
                                detectDragGesturesAfterLongPress(
                                    onDragStart = { _: Offset ->
                                        draggingId = frameId
                                        workingOrder = frames.map { it.id }
                                        dragOffsetX = 0f
                                    },
                                    onDrag = { change: PointerInputChange, amount: Offset ->
                                        change.consume()
                                        dragOffsetX += amount.x
                                        val order: List<String> = workingOrder
                                            ?: return@detectDragGesturesAfterLongPress
                                        var idx: Int = order.indexOf(frameId)
                                        val work: MutableList<String> = order.toMutableList()
                                        var dx: Float = dragOffsetX
                                        while (
                                            idx < work.size - 1 &&
                                            dx > cellWidthPx(work[idx + 1]) * 0.6f
                                        ) {
                                            val other = work[idx + 1]
                                            work[idx] = other
                                            work[idx + 1] = frameId
                                            dx -= cellWidthPx(other)
                                            idx++
                                        }
                                        while (
                                            idx > 0 &&
                                            dx < -cellWidthPx(work[idx - 1]) * 0.6f
                                        ) {
                                            val other = work[idx - 1]
                                            work[idx] = other
                                            work[idx - 1] = frameId
                                            dx += cellWidthPx(other)
                                            idx--
                                        }
                                        dragOffsetX = dx
                                        workingOrder = work
                                    },
                                    onDragEnd = {
                                        val order = workingOrder
                                        if (order != null && order != frames.map { it.id }) {
                                            onReorderCommit(order)
                                        }
                                        draggingId = null
                                        workingOrder = null
                                        dragOffsetX = 0f
                                    },
                                    onDragCancel = {
                                        draggingId = null
                                        workingOrder = null
                                        dragOffsetX = 0f
                                    }
                                )
                            }
                        ),
                    onSelect = {
                        if (playing) return@FrameCell
                        if (selectMode) {
                            selected = if (frameId in selected) selected - frameId
                            else selected + frameId
                        } else {
                            onSelect(frameId)
                        }
                    },
                    onExposureCommit = { exp: Int -> onExposureCommit(frameId, exp) }
                )
            }
        }
    }

    deleteTargets?.let { targets ->
        AlertDialog(
            onDismissRequest = { deleteTargets = null },
            title = {
                Text(if (targets.size == 1) "Delete this frame?" else "Delete ${targets.size} frames?")
            },
            text = { Text("Deletes the drawing on every layer. You can undo this.") },
            confirmButton = {
                TextButton(onClick = {
                    onDeleteFrames(targets)
                    deleteTargets = null
                    exitSelectMode()
                }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { deleteTargets = null }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun FrameCell(
    frame: Frame,
    number: Int,
    active: Boolean,
    checked: Boolean,
    aspect: Float,
    fps: Int,
    startSlot: Int,
    audioPeaks: FloatArray,
    version: Int,
    enabled: Boolean,
    editEnabled: Boolean,
    loadThumbnail: suspend (String, Int) -> Bitmap?,
    modifier: Modifier,
    onSelect: () -> Unit,
    onExposureCommit: (Int) -> Unit
) {
    val density = LocalDensity.current
    val heightPx = with(density) { THUMB_HEIGHT.roundToPx() }
    val stepPx = with(density) { EXPOSURE_STEP.toPx() }

    var thumb by remember(frame.id) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(frame.id, version) {
        thumb = loadThumbnail(frame.id, heightPx)?.asImageBitmap()
    }

    // Exposure drag: local live value so the cell stretches under the finger;
    // one commit (one undo entry) at drag end.
    val committedExposure by rememberUpdatedState(frame.exposure)
    var liveExposure by remember(frame.id) { mutableStateOf<Int?>(null) }
    var exposureStart by remember(frame.id) { mutableIntStateOf(1) }
    var exposureAccum by remember(frame.id) { mutableFloatStateOf(0f) }
    val shownExposure = liveExposure ?: frame.exposure

    val width = THUMB_HEIGHT * aspect +
        EXPOSURE_STEP * minOf(shownExposure - 1, MAX_VISUAL_EXPOSURE_STEPS)

    Box(
        modifier = modifier
            .padding(end = CELL_SPACING)
            .width(width)
            .clip(RoundedCornerShape(6.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
            .border(
                2.dp,
                when {
                    checked -> MaterialTheme.colorScheme.tertiary
                    active -> MaterialTheme.colorScheme.primary
                    else -> Color(0x30FFFFFF)
                },
                RoundedCornerShape(6.dp)
            )
            .clickable(enabled = enabled, onClick = onSelect)
    ) {
        Column {
            Box(modifier = Modifier.height(THUMB_HEIGHT).fillMaxWidth()) {
                thumb?.let {
                    Image(
                        bitmap = it,
                        contentDescription = null,
                        modifier = Modifier.height(THUMB_HEIGHT)
                    )
                }
                Text(
                    "$number",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White,
                    modifier = Modifier
                        .padding(2.dp)
                        .background(Color(0x99000000), RoundedCornerShape(4.dp))
                        .padding(horizontal = 4.dp)
                )
                if (checked) {
                    Text(
                        "✓",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(2.dp)
                            .background(
                                MaterialTheme.colorScheme.tertiary,
                                RoundedCornerShape(4.dp)
                            )
                            .padding(horizontal = 4.dp)
                    )
                }
                if (shownExposure > 1) {
                    Text(
                        "×$shownExposure",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White,
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(2.dp)
                            .background(Color(0x99000000), RoundedCornerShape(4.dp))
                            .padding(horizontal = 4.dp)
                    )
                }
            }
            if (audioPeaks.isNotEmpty()) {
                val waveColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f)
                Canvas(modifier = Modifier.fillMaxWidth().height(WAVE_HEIGHT)) {
                    val secondsPerSlot = 1f / fps.coerceAtLeast(1)
                    val startSec = startSlot * secondsPerSlot
                    val durSec = frame.exposure.coerceAtLeast(1) * secondsPerSlot
                    val step = 2.dp.toPx()
                    var x = 0f
                    while (x < size.width) {
                        val t = startSec + durSec * (x / size.width)
                        val peakIdx = (t * AudioImporter.PEAKS_PER_SECOND).toInt()
                        val v = if (peakIdx in audioPeaks.indices) audioPeaks[peakIdx] else 0f
                        drawLine(
                            color = waveColor,
                            start = Offset(x, size.height),
                            end = Offset(x, size.height - v * size.height),
                            strokeWidth = 1.5f
                        )
                        x += step
                    }
                }
            }
        }

        // Exposure drag handle (right edge).
        Box(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .width(16.dp)
                .fillMaxHeight()
                .then(
                    if (!editEnabled) Modifier
                    else Modifier.pointerInput(frame.id) {
                        detectHorizontalDragGestures(
                            onDragStart = { _: Offset ->
                                exposureStart = committedExposure
                                exposureAccum = 0f
                                liveExposure = committedExposure
                            },
                            onDragEnd = {
                                liveExposure?.let { onExposureCommit(it) }
                                liveExposure = null
                            },
                            onDragCancel = { liveExposure = null },
                            onHorizontalDrag = { change: PointerInputChange, dx: Float ->
                                change.consume()
                                exposureAccum += dx
                                liveExposure = (exposureStart + (exposureAccum / stepPx).toInt())
                                    .coerceIn(1, 99)
                            }
                        )
                    }
                ),
            contentAlignment = Alignment.Center
        ) {
            Text("‖", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private val THUMB_HEIGHT = 54.dp
private val WAVE_HEIGHT = 12.dp
private val EXPOSURE_STEP = 14.dp
private val CELL_SPACING = 4.dp
private const val MAX_VISUAL_EXPOSURE_STEPS = 8
