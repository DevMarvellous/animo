package com.animo.ui.editor

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.animo.canvas.DrawingView
import com.animo.data.ProjectStore
import com.animo.data.model.Project
import com.animo.engine.EditorSession
import java.io.File

/**
 * The drawing editor. Phase 2 scope: one layer, one frame, one pencil —
 * pan/zoom/rotate with two fingers, draw with one, autosaved constantly.
 */
@Composable
fun EditorScreen(project: Project, onBack: () -> Unit) {
    val context = LocalContext.current
    val session = remember(project.id) {
        EditorSession(ProjectStore(File(context.applicationContext.filesDir, "projects")), project)
    }
    var ready by remember(project.id) { mutableStateOf(false) }
    var drawingView by remember(project.id) { mutableStateOf<DrawingView?>(null) }

    LaunchedEffect(project.id) {
        session.load()
        ready = true
    }

    // The editor is landscape-first, like desktop animation software.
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
                        setContent(session.layerBitmap, session.project.width, session.project.height)
                        onStrokeCommitted = { session.markDirty() }
                        drawingView = this
                    }
                },
                modifier = Modifier.fillMaxSize()
            )
        } else {
            CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
        }

        // Minimal chrome overlay — real toolbars arrive in Phase 3.
        Row(
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(onClick = {
                session.saveAsync()
                onBack()
            }) { Text("← Projects") }
            Text(
                text = project.name,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        TextButton(
            onClick = { drawingView?.fitToScreen() },
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(8.dp)
        ) { Text("⛶ Fit") }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
