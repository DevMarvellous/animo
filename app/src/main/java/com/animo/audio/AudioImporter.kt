package com.animo.audio

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import com.animo.data.model.AudioInfo
import java.io.File
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Decodes an imported audio file (mp3/aac/wav/ogg — whatever MediaExtractor
 * handles) to raw 16-bit PCM at the source sample rate, plus a waveform-peaks
 * file for the timeline ([PEAKS_PER_SECOND] unsigned bytes per second).
 * Throws IllegalArgumentException with a user-readable message on failure.
 */
object AudioImporter {

    const val PEAKS_PER_SECOND = 50

    suspend fun import(
        context: Context,
        uri: Uri,
        fileName: String,
        pcmFile: File,
        waveformFile: File
    ): AudioInfo = withContext(Dispatchers.IO) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            try {
                extractor.setDataSource(context, uri, null)
            } catch (e: Exception) {
                throw IllegalArgumentException("Could not read this file.")
            }
            var trackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    trackIndex = i
                    format = f
                    break
                }
            }
            val trackFormat = format
                ?: throw IllegalArgumentException("No audio track found in this file.")
            extractor.selectTrack(trackIndex)
            val mime = trackFormat.getString(MediaFormat.KEY_MIME)!!
            val decoder = try {
                MediaCodec.createDecoderByType(mime)
            } catch (e: Exception) {
                throw IllegalArgumentException("This audio format is not supported.")
            }
            codec = decoder
            decoder.configure(trackFormat, null, null, 0)
            decoder.start()

            var sampleRate = trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var totalBytes = 0L

            // Waveform state: running max |sample| over fixed windows.
            val peaks = java.io.ByteArrayOutputStream()
            var windowSamples = (sampleRate.toLong() * channels / PEAKS_PER_SECOND)
                .toInt().coerceAtLeast(1)
            var windowCount = 0
            var windowMax = 0

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            pcmFile.parentFile?.mkdirs()
            pcmFile.outputStream().buffered().use { out ->
                while (!outputDone) {
                    if (!inputDone) {
                        val inIdx = decoder.dequeueInputBuffer(10_000)
                        if (inIdx >= 0) {
                            val buf = decoder.getInputBuffer(inIdx)!!
                            val n = extractor.readSampleData(buf, 0)
                            if (n < 0) {
                                decoder.queueInputBuffer(
                                    inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputDone = true
                            } else {
                                decoder.queueInputBuffer(inIdx, 0, n, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                    val outIdx = decoder.dequeueOutputBuffer(info, 10_000)
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val of = decoder.outputFormat
                        sampleRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        windowSamples = (sampleRate.toLong() * channels / PEAKS_PER_SECOND)
                            .toInt().coerceAtLeast(1)
                    } else if (outIdx >= 0) {
                        if (info.size > 0) {
                            val buf = decoder.getOutputBuffer(outIdx)!!
                            val chunk = ByteArray(info.size)
                            buf.position(info.offset)
                            buf.get(chunk)
                            out.write(chunk)
                            totalBytes += chunk.size
                            var i = 0
                            while (i + 1 < chunk.size) {
                                val s = ((chunk[i + 1].toInt() shl 8) or
                                    (chunk[i].toInt() and 0xFF))
                                windowMax = maxOf(windowMax, abs(s))
                                windowCount++
                                if (windowCount >= windowSamples) {
                                    peaks.write((windowMax shr 7).coerceAtMost(255))
                                    windowCount = 0
                                    windowMax = 0
                                }
                                i += 2
                            }
                        }
                        decoder.releaseOutputBuffer(outIdx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            outputDone = true
                        }
                    }
                }
            }
            if (totalBytes <= 0) {
                pcmFile.delete()
                throw IllegalArgumentException("Could not decode any audio from this file.")
            }
            waveformFile.parentFile?.mkdirs()
            waveformFile.writeBytes(peaks.toByteArray())
            val durationMs = totalBytes * 1000 / (sampleRate.toLong() * channels * 2)
            AudioInfo(
                fileName = fileName,
                sampleRate = sampleRate,
                channels = channels,
                durationMs = durationMs
            )
        } finally {
            try {
                codec?.stop()
            } catch (_: Exception) {
            }
            codec?.release()
            extractor.release()
        }
    }

    /** Loads waveform peaks as 0..1 floats; empty array if absent. */
    fun loadPeaks(waveformFile: File): FloatArray {
        if (!waveformFile.exists()) return FloatArray(0)
        val bytes = waveformFile.readBytes()
        return FloatArray(bytes.size) { (bytes[it].toInt() and 0xFF) / 255f }
    }
}
