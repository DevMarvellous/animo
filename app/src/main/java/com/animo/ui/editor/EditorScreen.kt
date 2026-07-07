package com.animo.ui.editor

import android.app.Activity
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.animo.audio.AudioImporter
import com.animo.canvas.BrushSettings
import com.animo.canvas.BrushType
import com.animo.canvas.DrawingView
import com.animo.canvas.LayerRender
import com.animo.data.ProjectStore
import com.animo.data.model.Project
import com.animo.engine.EditorSession
import com.animo.engine.MemoryBudget
import com.animo.engine.PlaybackController
import com.animo.export.Exporters
import com.animo.export.Mp4Exporter
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The drawing editor: canvas + floating tool chrome + bottom timeline.
 * Phase 5–10 scope: brushes/color/undo (3), layers (4), timeline/onion/
 * playback (5), exports (7/8/10), audio (9).
 */
@Composable
fun EditorScreen(project: Project, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember {
        ProjectStore(File(context.applicationContext.filesDir, "projects"))
    }
    val session = remember(project.id) { EditorSession(store, project) }
    val playback = remember(project.id) { PlaybackController(store, scope) }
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
    var showTimeline by remember { mutableStateOf(false) }

    // Playback / onion skin
    var playing by remember { mutableStateOf(false) }
    var onionEnabled by remember { mutableStateOf(false) }
    var onionPrev by remember { mutableIntStateOf(2) }
    var onionNext by remember { mutableIntStateOf(1) }
    var onionAlpha by remember { mutableFloatStateOf(0.4f) }
    var showOnionSettings by remember { mutableStateOf(false) }

    // Export
    var showExport by remember { mutableStateOf(false) }
    var exporting by remember { mutableStateOf(false) }
    var exportProgress by remember { mutableFloatStateOf(0f) }
    var exportMessage by remember { mutableStateOf<String?>(null) }
    var exportCancelRequested by remember { mutableStateOf(false) }
    var pendingMaxSide by remember { mutableIntStateOf(480) }
    var pendingWithSound by remember { mutableStateOf(false) }

    // Audio
    var importingAudio by remember { mutableStateOf(false) }
    var audioPeaks by remember(project.id) { mutableStateOf(FloatArray(0)) }

    // Bumped after every stroke/undo/redo/structural change so UI refreshes.
    var editTick by remember { mutableIntStateOf(0) }
    val canUndo = remember(editTick, ready) { ready && session.undoManager.canUndo() }
    val canRedo = remember(editTick, ready) { ready && session.undoManager.canRedo() }
    val layers = remember(editTick, ready) {
        if (ready) session.project.layers else emptyList()
    }
    val frames = remember(editTick, ready) {
        if (ready) session.project.frames else emptyList()
    }
    val activeLayerId = remember(editTick, ready) { if (ready) session.activeLayerId else "" }
    val activeFrameId = remember(editTick, ready) { if (ready) session.activeFrameId else "" }
    val hasAudio = remember(editTick, ready) { ready && session.project.audio != null }
    val maxLayers = remember(project.id) {
        MemoryBudget.maxLayers(project.width, project.height)
    }
    val aspect = project.width.toFloat() / project.height.toFloat()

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

    /** Runs a session op, then refreshes the canvas and dependent UI. */
    fun runOp(block: suspend () -> Unit) {
        scope.launch {
            block()
            refreshLayers()
            editTick++
        }
    }

    fun stopPlayback() {
        playback.stop()
        drawingView?.setPlaybackFrame(null)
        playing = false
    }

    fun startPlayback() {
        if (playing || !ready) return
        playing = true
        scope.launch {
            session.flush()
            playback.start(session.project, true) { bmp ->
                drawingView?.setPlaybackFrame(bmp)
            }
        }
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
            playback.stop()
            session.saveAsync()
        }
    }

    // Phase 6: save on ON_STOP (home button, screen off) and drop rebuildable
    // caches under memory pressure.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) session.saveAsync()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        val callbacks = object : ComponentCallbacks2 {
            override fun onConfigurationChanged(newConfig: Configuration) {}
            @Deprecated("ComponentCallbacks")
            override fun onLowMemory() {
                session.trimCaches()
            }

            override fun onTrimMemory(level: Int) {
                session.trimCaches()
            }
        }
        context.applicationContext.registerComponentCallbacks(callbacks)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            context.applicationContext.unregisterComponentCallbacks(callbacks)
        }
    }

    // Onion-skin baking: rebake when neighbors' content, the active frame, or
    // the settings change. Key excludes the active frame's own version — its
    // strokes are not part of the onion.
    val onionKey = remember(editTick, ready) {
        if (!ready) "" else {
            val p = session.project
            p.frames.filter { it.id != session.activeFrameId }
                .joinToString(",") { it.id + ":" + session.frameVersion(it.id) } +
                "|" + session.activeFrameId
        }
    }
    LaunchedEffect(onionKey, onionEnabled, onionPrev, onionNext, onionAlpha, playing, drawingView) {
        val view = drawingView ?: return@LaunchedEffect
        if (ready && onionEnabled && !playing) {
            view.setOnionSkins(session.buildOnionSkins(onionPrev, onionNext, onionAlpha))
        } else {
            view.setOnionSkins(emptyList())
        }
    }

    // Waveform peaks for the timeline.
    LaunchedEffect(hasAudio) {
        audioPeaks = if (hasAudio) {
            withContext(Dispatchers.IO) { AudioImporter.loadPeaks(store.waveformFile(project.id)) }
        } else {
            FloatArray(0)
        }
    }

    // ── SAF launchers ───────────────────────────────────────────
    fun runExport(
        block: suspend (onProgress: (Float) -> Unit, isCancelled: () -> Boolean) -> Boolean
    ) {
        exporting = true
        exportProgress = 0f
        exportMessage = null
        exportCancelRequested = false
        scope.launch {
            try {
                session.flush()
                val ok = block({ p -> exportProgress = p }, { exportCancelRequested })
                exportMessage = if (ok) "Done! File saved." else "Export cancelled."
            } catch (e: Exception) {
                exportMessage = e.message ?: "Export failed."
            } finally {
                exporting = false
            }
        }
    }

    val gifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("image/gif")
    ) { uri: Uri? ->
        if (uri != null) runExport { onProgress, isCancelled ->
            Exporters.exportGif(
                context, store, session.project, uri, pendingMaxSide, onProgress, isCancelled
            )
        }
    }
    val pngLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri != null) runExport { onProgress, isCancelled ->
            Exporters.exportPngSequence(
                context, store, session.project, uri, pendingMaxSide, onProgress, isCancelled
            )
        }
    }
    val mp4Launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("video/mp4")
    ) { uri: Uri? ->
        if (uri != null) runExport { onProgress, isCancelled ->
            Mp4Exporter.export(
                context, store, session.project, uri, pendingMaxSide,
                pendingWithSound, onProgress, isCancelled
            )
        }
    }
    val audioLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            importingAudio = true
            scope.launch {
                try {
                    val name = uri.lastPathSegment?.substringAfterLast('/')
                        ?.substringAfterLast(':') ?: "audio"
                    val info = AudioImporter.import(
                        context, uri, name,
                        store.pcmFile(session.project.id),
                        store.waveformFile(session.project.id)
                    )
                    session.setAudio(info)
                } catch (e: Exception) {
                    exportMessage = null
                    session.setAudio(null)
                }
                importingAudio = false
                editTick++
            }
        }
    }

    BackHandler {
        stopPlayback()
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
                stopPlayback()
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
                    if (playing) stopPlayback()
                    runOp { session.undo() }
                },
                enabled = canUndo
            ) { Text("↶ Undo") }
            TextButton(
                onClick = {
                    if (playing) stopPlayback()
                    runOp { session.redo() }
                },
                enabled = canRedo
            ) { Text("↷ Redo") }
            TextButton(
                onClick = {
                    stopPlayback()
                    exportMessage = null
                    showExport = true
                },
                enabled = ready
            ) { Text("⤴") }
            TextButton(onClick = { drawingView?.fitToScreen() }) { Text("⛶") }
        }

        // ── Left tool rail ──────────────────────────────────────
        // Height-bounded + vertically scrollable so it can never clip its
        // bottom buttons (Layers/Frames) off a short landscape screen —
        // the whole point is that every tool stays reachable on any device.
        Surface(
            modifier = Modifier
                .align(Alignment.CenterStart)
                .padding(start = 8.dp, top = 44.dp, bottom = 8.dp)
                .fillMaxHeight(),
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
            tonalElevation = 4.dp
        ) {
            Column(
                modifier = Modifier
                    .padding(6.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.Center
            ) {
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
                Spacer(Modifier.height(4.dp))
                ToolButton(
                    label = "▤",
                    name = "Layers",
                    selected = showLayerPanel,
                    onClick = { showLayerPanel = !showLayerPanel }
                )
                ToolButton(
                    label = "🎞",
                    name = "Frames",
                    selected = showTimeline,
                    onClick = {
                        showTimeline = !showTimeline
                        showColorPicker = false
                        if (!showTimeline) {
                            stopPlayback()
                            showOnionSettings = false
                        }
                    }
                )
            }
        }

        // ── Bottom: timeline OR brush sliders + color ───────────
        if (showTimeline && ready) {
            Surface(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .fillMaxWidth()
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
                tonalElevation = 4.dp
            ) {
                TimelinePanel(
                    frames = frames,
                    activeFrameId = activeFrameId,
                    aspect = aspect,
                    fps = project.fps,
                    playing = playing,
                    onionEnabled = onionEnabled,
                    hasAudio = hasAudio,
                    audioPeaks = audioPeaks,
                    importingAudio = importingAudio,
                    frameVersion = { id: String -> if (ready) session.frameVersion(id) else 0 },
                    loadThumbnail = { id: String, px: Int -> session.thumbnail(id, px) },
                    onSelect = { id: String -> runOp { session.selectFrame(id) } },
                    onAddFrame = { runOp { session.addFrame() } },
                    onDuplicateFrames = { ids: List<String> ->
                        runOp { session.duplicateFrames(ids) }
                    },
                    onDeleteFrames = { ids: List<String> ->
                        runOp { session.deleteFrames(ids) }
                    },
                    onExposureCommit = { id: String, exp: Int ->
                        runOp { session.setExposure(id, exp) }
                    },
                    onReorderCommit = { order: List<String> ->
                        runOp { session.reorderFrames(order) }
                    },
                    onTogglePlay = { if (playing) stopPlayback() else startPlayback() },
                    onToggleOnion = { onionEnabled = !onionEnabled },
                    onOnionSettings = { showOnionSettings = !showOnionSettings },
                    onImportAudio = { audioLauncher.launch(arrayOf("audio/*")) },
                    onRemoveAudio = { runOp { session.removeAudio() } }
                )
            }
        } else {
            // ── Bottom-left: size & opacity ─────────────────────
            Surface(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .navigationBarsPadding()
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
                        Text(
                            "${(brushOpacity * 100).toInt()}%",
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                }
            }

            // ── Bottom-right: color ─────────────────────────────
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .navigationBarsPadding()
                    .padding(16.dp)
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(Color(brushColor))
                    .border(2.dp, Color(0x66FFFFFF), CircleShape)
                    .clickable { showColorPicker = !showColorPicker }
            )
        }

        // ── Right edge: layer panel ─────────────────────────────
        if (showLayerPanel && ready) {
            Surface(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 8.dp, top = 44.dp, bottom = 8.dp)
                    .navigationBarsPadding()
                    .fillMaxHeight(),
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
                    onAdd = { runOp { session.addLayer() } },
                    onDelete = { id: String -> runOp { session.deleteLayer(id) } },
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
                    onMergeDown = { id: String -> runOp { session.mergeDown(id) } },
                    onReorderCommit = { newOrder: List<String> ->
                        runOp { session.reorderLayers(newOrder) }
                    }
                )
            }
        }

        // ── Onion settings popup ────────────────────────────────
        if (showOnionSettings && showTimeline) {
            Surface(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 12.dp, bottom = 132.dp),
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
                tonalElevation = 6.dp
            ) {
                Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
                    Text("Onion skin", style = MaterialTheme.typography.titleSmall)
                    StepperRow(
                        label = "Before",
                        value = onionPrev,
                        onChange = { onionPrev = it.coerceIn(0, 3) }
                    )
                    StepperRow(
                        label = "After",
                        value = onionNext,
                        onChange = { onionNext = it.coerceIn(0, 3) }
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Strength", style = MaterialTheme.typography.labelSmall)
                        Spacer(Modifier.width(6.dp))
                        Slider(
                            value = onionAlpha,
                            onValueChange = { onionAlpha = it },
                            valueRange = 0.1f..0.8f,
                            modifier = Modifier.width(120.dp)
                        )
                    }
                    TextButton(
                        onClick = { showOnionSettings = false },
                        modifier = Modifier.align(Alignment.End)
                    ) { Text("Done") }
                }
            }
        }

        if (showColorPicker && !showTimeline) {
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

    if (showExport) {
        ExportDialog(
            hasAudio = hasAudio,
            exporting = exporting,
            progress = exportProgress,
            message = exportMessage,
            onStartGif = { maxSide: Int ->
                pendingMaxSide = maxSide
                gifLauncher.launch("${project.name}.gif")
            },
            onStartPng = { maxSide: Int ->
                pendingMaxSide = maxSide
                pngLauncher.launch(null)
            },
            onStartMp4 = { maxSide: Int, withSound: Boolean ->
                pendingMaxSide = maxSide
                pendingWithSound = withSound
                mp4Launcher.launch("${project.name}.mp4")
            },
            onCancel = { exportCancelRequested = true },
            onDismiss = {
                showExport = false
                exportMessage = null
            }
        )
    }
}

@Composable
private fun StepperRow(label: String, value: Int, onChange: (Int) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.labelSmall, modifier = Modifier.width(52.dp))
        TextButton(onClick = { onChange(value - 1) }) { Text("−") }
        Text("$value")
        TextButton(onClick = { onChange(value + 1) }) { Text("+") }
    }
}

@Composable
private fun ToolButton(label: String, name: String, selected: Boolean, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .padding(vertical = 1.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(
                if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)
                else Color.Transparent
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 3.dp),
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
