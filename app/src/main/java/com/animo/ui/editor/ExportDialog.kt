package com.animo.ui.editor

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

private enum class ExportFormat(val label: String, val hint: String) {
    GIF("GIF", "Loops everywhere; larger files, 256 colors."),
    PNG("PNG frames", "One PNG per frame, into a folder you pick."),
    MP4("MP4 video", "Best for sharing; plays in any gallery.")
}

/**
 * Export options + progress. The actual work runs in EditorScreen (which owns
 * the SAF launchers); this dialog only collects the choices.
 */
@Composable
fun ExportDialog(
    hasAudio: Boolean,
    exporting: Boolean,
    progress: Float,
    message: String?,
    onStartGif: (Int) -> Unit,
    onStartPng: (Int) -> Unit,
    onStartMp4: (Int, Boolean) -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit
) {
    var format by remember { mutableStateOf(ExportFormat.MP4) }
    var maxSide by remember { mutableIntStateOf(480) }
    var withSound by remember { mutableStateOf(true) }

    AlertDialog(
        onDismissRequest = { if (!exporting) onDismiss() },
        title = { Text("Export") },
        text = {
            Column {
                when {
                    exporting -> {
                        Text("Exporting… keep Animo open.")
                        LinearProgressIndicator(
                            progress = { progress },
                            modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp)
                        )
                        Text(
                            "${(progress * 100).toInt()}%",
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                    message != null -> Text(message)
                    else -> {
                        ExportFormat.entries.forEach { f ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                RadioButton(selected = format == f, onClick = { format = f })
                                Text(f.label)
                            }
                        }
                        Text(
                            format.hint,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(top = 8.dp)
                        ) {
                            Text("Size", style = MaterialTheme.typography.labelSmall)
                            Spacer(modifier = Modifier.width(6.dp))
                            listOf(320, 480, 720).forEach { side ->
                                TextButton(onClick = { maxSide = side }) {
                                    Text(
                                        "${side}p",
                                        color = if (maxSide == side) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        }
                                    )
                                }
                            }
                        }
                        if (format == ExportFormat.MP4 && hasAudio) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(
                                    checked = withSound,
                                    onCheckedChange = { withSound = it }
                                )
                                Text("Include sound")
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            when {
                exporting -> TextButton(onClick = onCancel) { Text("Cancel") }
                message != null -> TextButton(onClick = onDismiss) { Text("Close") }
                else -> TextButton(onClick = {
                    when (format) {
                        ExportFormat.GIF -> onStartGif(maxSide)
                        ExportFormat.PNG -> onStartPng(maxSide)
                        ExportFormat.MP4 -> onStartMp4(maxSide, withSound && hasAudio)
                    }
                }) { Text("Export") }
            }
        },
        dismissButton = {
            if (!exporting && message == null) {
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        }
    )
}
