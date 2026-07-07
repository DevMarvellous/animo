package com.animo.ui.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.animo.data.model.Layer

/**
 * Floating layer panel: select/add/delete/rename/merge-down, visibility
 * toggle, opacity slider for the active layer, and long-press drag reorder.
 *
 * [layers] is in STORAGE order (index 0 = bottom); rows display top layer
 * first, so display order is the reverse. [onReorderCommit] receives the new
 * STORAGE-order id list.
 */
@Composable
fun LayerPanel(
    layers: List<Layer>,
    activeLayerId: String,
    maxLayers: Int,
    onSelect: (String) -> Unit,
    onAdd: () -> Unit,
    onDelete: (String) -> Unit,
    onRename: (String, String) -> Unit,
    onToggleVisible: (String) -> Unit,
    onOpacityLive: (String, Float) -> Unit,
    onOpacityCommit: (String, Float, Float) -> Unit,
    onMergeDown: (String) -> Unit,
    onReorderCommit: (List<String>) -> Unit
) {
    val atCap = layers.size >= maxLayers
    val activeLayer = layers.firstOrNull { it.id == activeLayerId }

    var renameTarget by remember { mutableStateOf<Layer?>(null) }
    var deleteTarget by remember { mutableStateOf<Layer?>(null) }

    // Drag-reorder state. workingOrder is the DISPLAY-order id list, non-null
    // only while a drag is in progress.
    var workingOrder by remember { mutableStateOf<List<String>?>(null) }
    var draggingId by remember { mutableStateOf<String?>(null) }
    var dragOffsetY: Float by remember { mutableFloatStateOf(0f) }
    val rowPx: Float = with(LocalDensity.current) { ROW_HEIGHT.toPx() }

    // Opacity gesture: remember the value at gesture start (and the latest
    // dragged value) so one undo entry covers the whole drag.
    var opacityGestureStart by remember { mutableStateOf<Float?>(null) }
    var opacityLiveValue by remember { mutableFloatStateOf(1f) }

    val displayOrder = workingOrder ?: layers.reversed().map { it.id }
    val layersById = layers.associateBy { it.id }

    Column(
        modifier = Modifier
            .width(230.dp)
            .fillMaxHeight()
            .padding(horizontal = 10.dp, vertical = 8.dp)
    ) {
        // ── Header (pinned) ─────────────────────────────────────
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Layers",
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = onAdd, enabled = !atCap) { Text("+ Add") }
        }
        if (atCap) {
            Text(
                "Layer limit: $maxLayers",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        // ── Rows (top layer first) — scrolls if they overflow ───
        // weight(1f, fill=false) lets the list shrink to content but never
        // push the pinned opacity row off-screen; the inner scroll takes over
        // once the rows exceed the space. A long-press is required to start a
        // drag-reorder, so a plain scroll swipe won't trigger one.
        Column(
            modifier = Modifier
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState())
        ) {
        displayOrder.forEach { layerId ->
            val layer = layersById[layerId] ?: return@forEach
            val isDragging = draggingId == layerId
            val isBottomLayer = layers.firstOrNull()?.id == layerId

            LayerRow(
                layer = layer,
                active = layer.id == activeLayerId,
                canDelete = layers.size > 1,
                canMergeDown = !isBottomLayer,
                modifier = Modifier
                    .zIndex(if (isDragging) 1f else 0f)
                    .graphicsLayer {
                        translationY = if (isDragging) dragOffsetY else 0f
                    }
                    .pointerInput(layers) {
                        detectDragGesturesAfterLongPress(
                            onDragStart = { _: Offset ->
                                draggingId = layerId
                                workingOrder = layers.reversed().map { it.id }
                                dragOffsetY = 0f
                            },
                            onDrag = { change: PointerInputChange, amount: Offset ->
                                change.consume()
                                dragOffsetY += amount.y
                                val order = workingOrder ?: return@detectDragGesturesAfterLongPress
                                var idx = order.indexOf(layerId)
                                val work = order.toMutableList()
                                while (dragOffsetY > rowPx * 0.6f && idx < work.size - 1) {
                                    work[idx] = work[idx + 1]
                                    work[idx + 1] = layerId
                                    idx++
                                    dragOffsetY -= rowPx
                                }
                                while (dragOffsetY < -rowPx * 0.6f && idx > 0) {
                                    work[idx] = work[idx - 1]
                                    work[idx - 1] = layerId
                                    idx--
                                    dragOffsetY += rowPx
                                }
                                workingOrder = work
                            },
                            onDragEnd = {
                                val order = workingOrder
                                val original = layers.reversed().map { it.id }
                                if (order != null && order != original) {
                                    onReorderCommit(order.reversed())
                                }
                                draggingId = null
                                workingOrder = null
                                dragOffsetY = 0f
                            },
                            onDragCancel = {
                                draggingId = null
                                workingOrder = null
                                dragOffsetY = 0f
                            }
                        )
                    },
                onSelect = { onSelect(layer.id) },
                onToggleVisible = { onToggleVisible(layer.id) },
                onRename = { renameTarget = layer },
                onMergeDown = { onMergeDown(layer.id) },
                onDelete = { deleteTarget = layer }
            )
        }
        }

        // ── Opacity for the active layer (pinned) ───────────────
        if (activeLayer != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Opacity", style = MaterialTheme.typography.labelSmall)
                Spacer(Modifier.width(6.dp))
                Slider(
                    value = activeLayer.opacity,
                    onValueChange = { value: Float ->
                        if (opacityGestureStart == null) {
                            opacityGestureStart = activeLayer.opacity
                        }
                        opacityLiveValue = value
                        onOpacityLive(activeLayer.id, value)
                    },
                    onValueChangeFinished = {
                        val start = opacityGestureStart
                        if (start != null) {
                            onOpacityCommit(activeLayer.id, start, opacityLiveValue)
                        }
                        opacityGestureStart = null
                    },
                    valueRange = 0f..1f,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    "${(activeLayer.opacity * 100).toInt()}%",
                    style = MaterialTheme.typography.labelSmall
                )
            }
        }
    }

    // ── Dialogs ─────────────────────────────────────────────────
    renameTarget?.let { target ->
        RenameLayerDialog(
            currentName = target.name,
            onConfirm = { newName: String ->
                onRename(target.id, newName)
                renameTarget = null
            },
            onDismiss = { renameTarget = null }
        )
    }

    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("Delete \"${target.name}\"?") },
            text = { Text("Deletes this layer's artwork. You can undo this.") },
            confirmButton = {
                TextButton(onClick = {
                    onDelete(target.id)
                    deleteTarget = null
                }) {
                    Text("Delete", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun LayerRow(
    layer: Layer,
    active: Boolean,
    canDelete: Boolean,
    canMergeDown: Boolean,
    modifier: Modifier,
    onSelect: () -> Unit,
    onToggleVisible: () -> Unit,
    onRename: () -> Unit,
    onMergeDown: () -> Unit,
    onDelete: () -> Unit
) {
    var menuOpen by remember { mutableStateOf(false) }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(ROW_HEIGHT)
            .clip(RoundedCornerShape(8.dp))
            .background(
                if (active) MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)
                else Color.Transparent
            )
            .clickable(onClick = onSelect),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier.size(32.dp).clickable(onClick = onToggleVisible),
            contentAlignment = Alignment.Center
        ) {
            Text(
                "👁",
                color = if (layer.visible) MaterialTheme.colorScheme.onSurface
                else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.3f)
            )
        }
        Text(
            layer.name,
            style = MaterialTheme.typography.bodySmall,
            color = if (active) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            modifier = Modifier.weight(1f).padding(horizontal = 4.dp)
        )
        Box {
            Box(
                modifier = Modifier.size(32.dp).clickable { menuOpen = true },
                contentAlignment = Alignment.Center
            ) {
                Text("⋮", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                DropdownMenuItem(
                    text = { Text("Rename") },
                    onClick = {
                        menuOpen = false
                        onRename()
                    }
                )
                if (canMergeDown) {
                    DropdownMenuItem(
                        text = { Text("Merge down") },
                        onClick = {
                            menuOpen = false
                            onMergeDown()
                        }
                    )
                }
                DropdownMenuItem(
                    text = { Text("Delete", color = MaterialTheme.colorScheme.error) },
                    enabled = canDelete,
                    onClick = {
                        menuOpen = false
                        onDelete()
                    }
                )
            }
        }
    }
}

@Composable
private fun RenameLayerDialog(
    currentName: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var name by remember { mutableStateOf(currentName) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Rename layer") },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                singleLine = true,
                label = { Text("Name") }
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(name.trim()) },
                enabled = name.isNotBlank()
            ) { Text("Rename") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

private val ROW_HEIGHT = 44.dp
