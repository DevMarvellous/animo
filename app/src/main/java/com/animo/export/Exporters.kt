package com.animo.export

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import com.animo.data.ProjectStore
import com.animo.data.model.Project
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * GIF and PNG-sequence exports. Both render each drawing once from flushed
 * cels (call session.flush() first) and report 0..1 progress. Returns true
 * on success, false when cancelled; throws with a readable message on error.
 */
object Exporters {

    suspend fun exportGif(
        context: Context,
        store: ProjectStore,
        project: Project,
        uri: Uri,
        maxSide: Int,
        onProgress: (Float) -> Unit,
        isCancelled: () -> Boolean
    ): Boolean = withContext(Dispatchers.Default) {
        val (w, h) = FrameRenderer.outputSize(project, maxSide)
        val stream = context.contentResolver.openOutputStream(uri)
            ?: throw IllegalStateException("Could not open the output file.")
        var completed = false
        try {
            stream.buffered().use { out ->
                val enc = GifEncoder(out, w, h)
                enc.begin(true)
                for ((i, frame) in project.frames.withIndex()) {
                    if (isCancelled()) return@use
                    val bmp = FrameRenderer.render(store, project, frame.id, w, h)
                    val delayCs =
                        (frame.exposure.coerceAtLeast(1) * 100 + project.fps / 2) / project.fps
                    enc.addFrame(bmp, delayCs)
                    bmp.recycle()
                    onProgress((i + 1).toFloat() / project.frames.size)
                }
                enc.finish()
                completed = true
            }
        } finally {
            if (!completed) deleteQuietly(context, uri)
        }
        completed
    }

    suspend fun exportPngSequence(
        context: Context,
        store: ProjectStore,
        project: Project,
        treeUri: Uri,
        maxSide: Int,
        onProgress: (Float) -> Unit,
        isCancelled: () -> Boolean
    ): Boolean = withContext(Dispatchers.Default) {
        val (w, h) = FrameRenderer.outputSize(project, maxSide)
        val tree = DocumentFile.fromTreeUri(context, treeUri)
            ?: throw IllegalStateException("Could not open the chosen folder.")
        val safeName = project.name.replace(Regex("[^A-Za-z0-9 _-]"), "").trim()
            .ifEmpty { "animo" }
        val dir = tree.createDirectory("${safeName}_frames_${System.currentTimeMillis() / 1000}")
            ?: throw IllegalStateException("Could not create a folder there.")
        val total = project.frames.sumOf { it.exposure.coerceAtLeast(1) }
        var slot = 0
        for (frame in project.frames) {
            if (isCancelled()) return@withContext false
            val bmp = FrameRenderer.render(store, project, frame.id, w, h)
            val pngBytes = ByteArrayOutputStream().let { baos ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, baos)
                bmp.recycle()
                baos.toByteArray()
            }
            // One file per timeline slot: an exposure-N drawing repeats so
            // the sequence plays at the right speed in any video editor.
            repeat(frame.exposure.coerceAtLeast(1)) {
                if (isCancelled()) return@withContext false
                slot++
                val name = "frame_" + slot.toString().padStart(4, '0') + ".png"
                val doc = dir.createFile("image/png", name)
                    ?: throw IllegalStateException("Could not create $name.")
                context.contentResolver.openOutputStream(doc.uri)?.use { it.write(pngBytes) }
                onProgress(slot.toFloat() / total)
            }
        }
        true
    }

    fun deleteQuietly(context: Context, uri: Uri) {
        try {
            DocumentsContract.deleteDocument(context.contentResolver, uri)
        } catch (_: Exception) {
        }
    }
}
