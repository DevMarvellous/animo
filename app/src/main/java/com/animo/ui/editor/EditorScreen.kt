package com.animo.ui.editor

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.animo.canvas.BrushSettings
import com.animo.canvas.BrushType
import com.animo.canvas.DrawingView
import com.animo.canvas.LayerRender
import com.animo.data.ProjectStore
import com.animo.data.model.Project
import com.animo.engine.EditorSession
import com.animo.engine.MemoryBudget
import java.io.File
import kotlinx.coroutines.launch

/**
 * The drawing editor: canvas + floating tool chrome.
 * Phase 3 scope: 4 brushes, size/opacity, color picker, undo/redo.
 */
@Composable
fun EditorScreen(project: Project, onBack: () -> Unit) {
    val context = LocalContext.current
    val session = remember(project.id) {
        EditorSession(ProjectStore(File(context.applicationContext.filesDir, "projects")), project)
    }
    var ready by remember(project.id) { mutableStateOf(false) }
    var drawingView by remember(project.id) { mutableStateOf<DrawingView?>(null) }

    // Brush state
    var brushType by remember { mutableStateOf(BrushType.PENCIL) }
    var brushSize by remember { mutableFloatStateOf(6f) }
    var brushOpacity by remember { mutableFloatStateOf(1f) }
    var brushColor by remember { mutableIntStateOf(0xFF1A1A1A.toInt()) }
    var recentColors by remember { mutableStateOf(listOf<Int>()) }
    var showColorPicker by remember { mutableStateOf(false) }
    var showLayerPanel by remember { mutableStateOf(false) }

    // Bumped after every stroke/undo/redo/layer change so dependent UI refreshes.
    var editTick by remember { mutableIntStateOf(0) }
    val canUndo = remember(editTick, ready) { ready && session.undoManager.canUndo() }
    val canRedo = remember(editTick, ready) { ready && session.undoManager.canRedo() }
    val layers = remember(editTick, ready) {
        if (ready) session.project.layers else emptyList()
    }
    val activeLayerId = remember(editTick, ready) { if (ready) session.activeLayerId else "" }
    val maxLayers = remember(project.id) {
        MemoryBudget.maxLayers(project.width, project.height)
    }

    val scope = rememberCoroutineScope()
    val brush = BrushSettings(brushType, brushSize, brushOpacity, brushColor)

    // Pushes the session's current layer stack into the DrawingView.
    fun refreshLayers() {
        val view = drawingView ?: return
        val bitmaps = session.layerBitmaps()
        val render = session.project.layers.mapIndexedNotNull { index, layer ->
            bitmaps.getOrNull(index)?.let { bmp ->
                LayerRender(bmp, layer.opacity, layer.visible)
            }
        }
        view.setLayers(render, session.activeLayerIndex())
    }

    LaunchedEffect(project.id) {
        session.load()
        ready = true
    }

    DisposableEffect(Unit) {
        val activity = context.findActivity()
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        onDispose {
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            session.saveAsync()
        }
    }

    BackHandler {
        session.saveAsync()
        onBack()
    }

    Box(modifier = Modifier.fillMaxSize()) {
        if (ready) {
            AndroidView(
                factory = { ctx ->
                    DrawingView(ctx).apply {
                        setCanvasSize(session.project.width, session.project.height)
                        drawingView = this
                        refreshLayers()
                    }
                },
                update = { view ->
                    view.brush = brush
                    view.onStrokeFinished = { path: android.graphics.Path ->
                        session.commitStroke(path, view.brush)
                        editTick++
                    }
                },
                modifier = Modifier.fillMaxSize()
            )
        } else {
            CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
        }

        // ── Top bar ─────────────────────────────────────────────
        Row(
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(onClick = {
                session.saveAsync()
                onBack()
            }) { Text("←") }
            Text(
                text = project.name,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        Row(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(
                onClick = {
                    scope.launch {
                        if (session.undo()) {
                            refreshLayers()
                            editTick++
                        }
                    }
                },
                enabled = canUndo
            ) { Text("↶ Undo") }
            TextButton(
                onClick = {
                    scope.launch {
                        if (session.redo()) {
                            refreshLayers()
                            editTick++
                        }
                    }
                },
                enabled = canRedo
            ) { Text("↷ Redo") }
            TextButton(onClick = { drawingView?.fitToScreen() }) { Text("⛶") }
        }

        // ── Left tool rail ──────────────────────────────────────
        Surface(
            modifier = Modifier
                .align(Alignment.CenterStart)
                .padding(start = 8.dp),
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
            tonalElevation = 4.dp
        ) {
            Column(modifier = Modifier.padding(6.dp)) {
                BrushType.entries.forEach { type ->
                    ToolButton(
                        label = when (type) {
                            BrushType.PENCIL -> "✏️"
                            BrushType.PEN -> "🖊️"
                            BrushType.MARKER -> "🖍️"
                            BrushType.ERASER -> "🧽"
                        },
                        name = type.label,
                        selected = brushType == type,
                        onClick = { brushType = type }
                    )
                }
                Spacer(Modifier.height(6.dp))
                ToolButton(
                    label = "▤",
                    name = "Layers",
                    selected = showLayerPanel,
                    onClick = { showLayerPanel = !showLayerPanel }
                )
            }
        }

        // ── Bottom-left: size & opacity ─────────────────────────
        Surface(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(8.dp),
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
            tonalElevation = 4.dp
        ) {
            Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Size", style = MaterialTheme.typography.labelSmall)
                    Spacer(Modifier.width(8.dp))
                    Slider(
                        value = brushSize,
                        onValueChange = { brushSize = it },
                        valueRange = 1f..60f,
                        modifier = Modifier.width(150.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text("${brushSize.toInt()}", style = MaterialTheme.typography.labelSmall)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Ink ", style = MaterialTheme.typography.labelSmall)
                    Spacer(Modifier.width(8.dp))
                    Slider(
                        value = brushOpacity,
                        onValueChange = { brushOpacity = it },
                        valueRange = 0.05f..1f,
                        modifier = Modifier.width(150.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text("${(brushOpacity * 100).toInt()}%", style = MaterialTheme.typography.labelSmall)
                }
            }
        }

        // ── Bottom-right: color ─────────────────────────────────
        Box(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(16.dp)
                .size(44.dp)
                .clip(CircleShape)
                .background(Color(brushColor))
                .border(2.dp, Color(0x66FFFFFF), CircleShape)
                .clickable { showColorPicker = !showColorPicker }
        )

        // ── Right edge: layer panel ─────────────────────────────
        if (showLayerPanel && ready) {
            Surface(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 8.dp),
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
                tonalElevation = 4.dp
            ) {
                LayerPanel(
                    layers = layers,
                    activeLayerId = activeLayerId,
                    maxLayers = maxLayers,
                    onSelect = { id: String ->
                        session.selectLayer(id)
                        refreshLayers()
                        editTick++
                    },
                    onAdd = {
                        scope.launch {
                            session.addLayer()
                            refreshLayers()
                            editTick++
                        }
                    },
                    onDelete = { id: String ->
                        scope.launch {
                            session.deleteLayer(id)
                            refreshLayers()
                            editTick++
                        }
                    },
                    onRename = { id: String, name: String ->
                        session.renameLayer(id, name)
                        editTick++
                    },
                    onToggleVisible = { id: String ->
                        val layer = session.project.layers.firstOrNull { it.id == id }
                        if (layer != null) {
                            session.setLayerVisibility(id, !layer.visible)
                            refreshLayers()
                            editTick++
                        }
                    },
                    onOpacityLive = { id: String, value: Float ->
                        session.setLayerOpacityLive(id, value)
                        refreshLayers()
                        editTick++
                    },
                    onOpacityCommit = { id: String, start: Float, end: Float ->
                        session.commitOpacityChange(id, start, end)
                        editTick++
                    },
                    onMergeDown = { id: String ->
                        scope.launch {
                            session.mergeDown(id)
                            refreshLayers()
                            editTick++
                        }
                    },
                    onReorderCommit = { newOrder: List<String> ->
                        scope.launch {
                            session.reorderLayers(newOrder)
                            refreshLayers()
                            editTick++
                        }
                    }
                )
            }
        }

        if (showColorPicker) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 16.dp, bottom = 68.dp)
            ) {
                ColorPickerPanel(
                    initialColor = brushColor,
                    recentColors = recentColors,
                    onColorChange = { brushColor = it },
                    onDone = {
                        showColorPicker = false
                        recentColors = (listOf(brushColor) + recentColors).distinct().take(8)
                    }
                )
            }
        }
    }
}

@Composable
private fun ToolButton(label: String, name: String, selected: Boolean, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .padding(2.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(
                if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)
                else Color.Transparent
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(label, style = MaterialTheme.typography.titleMedium)
        Text(
            name,
            style = MaterialTheme.typography.labelSmall,
            color = if (selected) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
