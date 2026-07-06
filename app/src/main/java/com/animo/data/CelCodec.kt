package com.animo.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Encodes/decodes cel bitmaps to disk. Lossless WebP on API 30+ (smaller),
 * PNG below. Decoding sniffs magic bytes, so the extension never matters.
 * Writes are atomic (temp + rename) — a crash mid-save never corrupts a cel.
 */
object CelCodec {

    fun save(bitmap: Bitmap, file: File) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.outputStream().buffered().use { out ->
            val format = if (Build.VERSION.SDK_INT >= 30) {
                Bitmap.CompressFormat.WEBP_LOSSLESS
            } else {
                Bitmap.CompressFormat.PNG
            }
            bitmap.compress(format, 100, out)
        }
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE)
    }

    /** Loads a cel as a mutable ARGB_8888 bitmap, or null if absent/corrupt. */
    fun load(file: File): Bitmap? {
        if (!file.exists()) return null
        val opts = BitmapFactory.Options().apply {
            inMutable = true
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeFile(file.path, opts)
    }
}
