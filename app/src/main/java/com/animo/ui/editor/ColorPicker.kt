package com.animo.ui.editor

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp

private val PRESET_SWATCHES = listOf(
    0xFF000000, 0xFFFFFFFF, 0xFF7F7F7F, 0xFFC1C1C1,
    0xFFE53935, 0xFFFB8C00, 0xFFFDD835, 0xFF43A047,
    0xFF00ACC1, 0xFF1E88E5, 0xFF8E24AA, 0xFFD81B60,
    0xFF6D4C41, 0xFFA1887F, 0xFFFFCC80, 0xFF90CAF9
).map { it.toInt() }

/**
 * HSV color picker: saturation/brightness box, hue bar, preset swatches and
 * recent colors. Reports every change live via [onColorChange].
 */
@Composable
fun ColorPickerPanel(
    initialColor: Int,
    recentColors: List<Int>,
    onColorChange: (Int) -> Unit,
    onDone: () -> Unit
) {
    val initialHsv = remember(initialColor) {
        val hsv = FloatArray(3)
        android.graphics.Color.colorToHSV(initialColor, hsv)
        hsv
    }
    var hue by remember { mutableFloatStateOf(initialHsv[0]) }
    var sat by remember { mutableFloatStateOf(initialHsv[1]) }
    var bright by remember { mutableFloatStateOf(initialHsv[2]) }

    fun report() = onColorChange(android.graphics.Color.HSVToColor(floatArrayOf(hue, sat, bright)))

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 6.dp
    ) {
        Column(modifier = Modifier.padding(14.dp).width(232.dp)) {

            // Saturation (x) / brightness (y) box
            val hueColor = Color(android.graphics.Color.HSVToColor(floatArrayOf(hue, 1f, 1f)))
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(130.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .pointerInput(hue) {
                        detectDragGestures { change, _ ->
                            sat = (change.position.x / size.width).coerceIn(0f, 1f)
                            bright = 1f - (change.position.y / size.height).coerceIn(0f, 1f)
                            report()
                        }
                    }
                    .pointerInput(hue) {
                        detectTapGestures { pos ->
                            sat = (pos.x / size.width).coerceIn(0f, 1f)
                            bright = 1f - (pos.y / size.height).coerceIn(0f, 1f)
                            report()
                        }
                    }
            ) {
                drawRect(Brush.horizontalGradient(listOf(Color.White, hueColor)))
                drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color.Black)))
                drawCircle(
                    color = Color.White,
                    radius = 7.dp.toPx(),
                    center = Offset(sat * size.width, (1f - bright) * size.height),
                    style = Stroke(width = 2.dp.toPx())
                )
            }

            Spacer(Modifier.height(10.dp))

            // Hue bar
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(22.dp)
                    .clip(RoundedCornerShape(11.dp))
                    .pointerInput(Unit) {
                        detectDragGestures { change, _ ->
                            hue = (change.position.x / size.width).coerceIn(0f, 1f) * 360f
                            report()
                        }
                    }
                    .pointerInput(Unit) {
                        detectTapGestures { pos ->
                            hue = (pos.x / size.width).coerceIn(0f, 1f) * 360f
                            report()
                        }
                    }
            ) {
                drawRect(
                    Brush.horizontalGradient(
                        listOf(
                            Color.Red, Color.Yellow, Color.Green,
                            Color.Cyan, Color.Blue, Color.Magenta, Color.Red
                        )
                    )
                )
                drawCircle(
                    color = Color.White,
                    radius = 8.dp.toPx(),
                    center = Offset((hue / 360f) * size.width, size.height / 2f),
                    style = Stroke(width = 2.dp.toPx())
                )
            }

            Spacer(Modifier.height(12.dp))

            SwatchGrid(colors = PRESET_SWATCHES, onPick = { picked ->
                val hsv = FloatArray(3)
                android.graphics.Color.colorToHSV(picked, hsv)
                hue = hsv[0]; sat = hsv[1]; bright = hsv[2]
                onColorChange(picked)
            })

            if (recentColors.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "Recent",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(4.dp))
                SwatchGrid(colors = recentColors, onPick = { picked ->
                    val hsv = FloatArray(3)
                    android.graphics.Color.colorToHSV(picked, hsv)
                    hue = hsv[0]; sat = hsv[1]; bright = hsv[2]
                    onColorChange(picked)
                })
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = onDone) { Text("Done") }
            }
        }
    }
}

@Composable
private fun SwatchGrid(colors: List<Int>, onPick: (Int) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        colors.chunked(8).forEach { rowColors ->
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                rowColors.forEach { c ->
                    androidx.compose.foundation.layout.Box(
                        modifier = Modifier
                            .size(22.dp)
                            .clip(CircleShape)
                            .background(Color(c))
                            .border(1.dp, Color(0x33FFFFFF), CircleShape)
                            .clickable { onPick(c) }
                    )
                }
            }
        }
    }
}
