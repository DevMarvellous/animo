package com.animo.export

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.view.Surface
import com.animo.data.ProjectStore
import com.animo.data.model.Project
import java.io.File
import java.nio.ByteBuffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * MP4 export: H.264 via a MediaCodec input surface + lockHardwareCanvas (no
 * OpenGL, no ffmpeg), optional AAC-LC audio track re-encoded from the
 * project's PCM. Written to a cacheDir temp file (MediaMuxer needs a real
 * seekable file), then stream-copied to the SAF uri.
 *
 * Surface-input frame timestamps are wall-clock and therefore useless — every
 * video sample's pts is rewritten to N·1_000_000/fps. Output order equals
 * input order (baseline H.264, no B-frames), so a simple counter is exact.
 */
object Mp4Exporter {

    suspend fun export(
        context: Context,
        store: ProjectStore,
        project: Project,
        uri: Uri,
        maxSide: Int,
        includeAudio: Boolean,
        onProgress: (Float) -> Unit,
        isCancelled: () -> Boolean
    ): Boolean = withContext(Dispatchers.Default) {
        val (rawW, rawH) = FrameRenderer.outputSize(project, maxSide)
        // Vendor encoders are picky about dimensions — round down to ×16.
        val w = ((rawW / 16) * 16).coerceAtLeast(16)
        val h = ((rawH / 16) * 16).coerceAtLeast(16)
        val fps = project.fps.coerceAtLeast(1)
        val slots = project.frames.flatMap { f ->
            List(f.exposure.coerceAtLeast(1)) { f.id }
        }
        if (slots.isEmpty()) return@withContext false

        val audioInfo = if (includeAudio) project.audio else null
        val pcmFile = store.pcmFile(project.id)
        val useAudio = audioInfo != null && pcmFile.exists()

        val temp = File(context.cacheDir, "animo_export_${System.currentTimeMillis()}.mp4")
        var videoCodec: MediaCodec? = null
        var audioCodec: MediaCodec? = null
        var surface: Surface? = null
        var muxerRef: MediaMuxer? = null
        var muxerStarted = false
        var success = false
        try {
            val muxer = MediaMuxer(temp.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxerRef = muxer

            val videoFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h)
            videoFormat.setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
            )
            videoFormat.setInteger(
                MediaFormat.KEY_BIT_RATE,
                (w.toLong() * h * fps / 5).toInt().coerceIn(500_000, 8_000_000)
            )
            videoFormat.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            videoFormat.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            val venc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            videoCodec = venc
            venc.configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val inputSurface = venc.createInputSurface()
            surface = inputSurface
            venc.start()

            var aenc: MediaCodec? = null
            if (useAudio) {
                val info = audioInfo!!
                val audioFormat = MediaFormat.createAudioFormat(
                    MediaFormat.MIMETYPE_AUDIO_AAC, info.sampleRate, info.channels
                )
                audioFormat.setInteger(
                    MediaFormat.KEY_AAC_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.AACObjectLC
                )
                audioFormat.setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                audioCodec = enc
                aenc = enc
                enc.configure(audioFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                enc.start()
            }

            var videoTrack = -1
            var audioTrack = -1

            // Samples produced before both track formats are known are held
            // here and written the moment the muxer starts.
            class PendingSample(
                val video: Boolean,
                val data: ByteArray,
                val flags: Int,
                val ptsUs: Long
            )

            val pendingSamples = mutableListOf<PendingSample>()

            fun maybeStartMuxer() {
                if (muxerStarted || videoTrack < 0 || (useAudio && audioTrack < 0)) return
                muxer.start()
                muxerStarted = true
                val bi = MediaCodec.BufferInfo()
                for (s in pendingSamples) {
                    bi.set(0, s.data.size, s.ptsUs, s.flags)
                    muxer.writeSampleData(
                        if (s.video) videoTrack else audioTrack,
                        ByteBuffer.wrap(s.data),
                        bi
                    )
                }
                pendingSamples.clear()
            }

            fun writeSample(isVideo: Boolean, buf: ByteBuffer, info: MediaCodec.BufferInfo) {
                if (muxerStarted) {
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    muxer.writeSampleData(if (isVideo) videoTrack else audioTrack, buf, info)
                } else {
                    val data = ByteArray(info.size)
                    buf.position(info.offset)
                    buf.get(data)
                    pendingSamples.add(
                        PendingSample(isVideo, data, info.flags, info.presentationTimeUs)
                    )
                }
            }

            // ── Video draining ──────────────────────────────────────────
            val vInfo = MediaCodec.BufferInfo()
            var videoSampleIndex = 0L
            var videoDone = false

            fun drainVideo(untilEos: Boolean) {
                var idleSpins = 0
                while (!videoDone) {
                    val idx = venc.dequeueOutputBuffer(vInfo, if (untilEos) 10_000L else 0L)
                    if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        if (!untilEos) return
                        if (++idleSpins > 500) return // ~5 s safety valve
                        continue
                    }
                    if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        videoTrack = muxer.addTrack(venc.outputFormat)
                        maybeStartMuxer()
                        continue
                    }
                    if (idx < 0) continue
                    idleSpins = 0
                    val buf = venc.getOutputBuffer(idx)!!
                    if (vInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        vInfo.size = 0 // csd travels in the track format
                    }
                    if (vInfo.size > 0) {
                        vInfo.presentationTimeUs = videoSampleIndex * 1_000_000L / fps
                        videoSampleIndex++
                        writeSample(true, buf, vInfo)
                    }
                    val eos = vInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    venc.releaseOutputBuffer(idx, false)
                    if (eos) videoDone = true
                }
            }

            // ── Audio feeding/draining ──────────────────────────────────
            val pcmStream = if (useAudio) pcmFile.inputStream().buffered() else null
            val bytesPerPcmFrame = if (useAudio) 2 * audioInfo!!.channels else 2
            val targetPcmFrames =
                if (useAudio) slots.size.toLong() * audioInfo!!.sampleRate / fps else 0L
            var pcmFramesFed = 0L
            var audioInputDone = false
            var audioDone = !useAudio
            val aInfo = MediaCodec.BufferInfo()
            val pcmChunk = ByteArray(8192)

            fun feedAudioChunk() {
                val enc = aenc ?: return
                if (audioInputDone) return
                val idx = enc.dequeueInputBuffer(10_000L)
                if (idx < 0) return
                val buf = enc.getInputBuffer(idx)!!
                buf.clear()
                val ptsUs = pcmFramesFed * 1_000_000L / audioInfo!!.sampleRate
                val remainingFrames = targetPcmFrames - pcmFramesFed
                if (remainingFrames <= 0) {
                    enc.queueInputBuffer(idx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    audioInputDone = true
                    return
                }
                val maxBytes = minOf(
                    buf.capacity().toLong(),
                    pcmChunk.size.toLong(),
                    remainingFrames * bytesPerPcmFrame
                ).toInt()
                var n = pcmStream?.read(pcmChunk, 0, maxBytes) ?: -1
                if (n <= 0) {
                    // Song shorter than the animation: pad with silence.
                    java.util.Arrays.fill(pcmChunk, 0, maxBytes, 0)
                    n = maxBytes
                }
                n -= n % bytesPerPcmFrame
                if (n <= 0) {
                    enc.queueInputBuffer(idx, 0, 0, ptsUs, 0)
                    return
                }
                buf.put(pcmChunk, 0, n)
                enc.queueInputBuffer(idx, 0, n, ptsUs, 0)
                pcmFramesFed += n / bytesPerPcmFrame
            }

            fun drainAudio(untilEos: Boolean) {
                val enc = aenc ?: return
                var idleSpins = 0
                while (!audioDone) {
                    val idx = enc.dequeueOutputBuffer(aInfo, if (untilEos) 10_000L else 0L)
                    if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        if (!untilEos) return
                        if (++idleSpins > 500) return
                        if (!audioInputDone) feedAudioChunk()
                        continue
                    }
                    if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        audioTrack = muxer.addTrack(enc.outputFormat)
                        maybeStartMuxer()
                        continue
                    }
                    if (idx < 0) continue
                    idleSpins = 0
                    val buf = enc.getOutputBuffer(idx)!!
                    if (aInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        aInfo.size = 0
                    }
                    if (aInfo.size > 0) writeSample(false, buf, aInfo)
                    val eos = aInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    enc.releaseOutputBuffer(idx, false)
                    if (eos) audioDone = true
                    if (!untilEos) return
                }
            }

            // Prime the audio encoder until its output format (with csd) is
            // known — the muxer cannot start before both tracks are added.
            if (useAudio) {
                var spins = 0
                while (audioTrack < 0 && spins++ < 500) {
                    feedAudioChunk()
                    drainAudio(false)
                }
                if (audioTrack < 0) {
                    throw IllegalStateException("The audio encoder did not start.")
                }
            }

            // ── Render every timeline slot into the encoder surface ─────
            val dstRect = Rect(0, 0, w, h)
            var lastFrameId: String? = null
            var frameBmp: Bitmap? = null
            var cancelled = false
            for ((i, frameId) in slots.withIndex()) {
                if (isCancelled()) {
                    cancelled = true
                    break
                }
                if (frameId != lastFrameId) {
                    frameBmp?.recycle()
                    frameBmp = FrameRenderer.render(store, project, frameId, w, h)
                    lastFrameId = frameId
                }
                val canvas = inputSurface.lockHardwareCanvas()
                try {
                    canvas.drawBitmap(frameBmp!!, null, dstRect, null)
                } finally {
                    inputSurface.unlockCanvasAndPost(canvas)
                }
                drainVideo(false)
                if (useAudio && !audioInputDone) {
                    // Interleave roughly: keep the audio encoder fed as the
                    // video progresses through the timeline.
                    val wantFrames = (i + 1).toLong() * audioInfo!!.sampleRate / fps
                    var spins = 0
                    while (pcmFramesFed < wantFrames && !audioInputDone && spins++ < 100) {
                        feedAudioChunk()
                        drainAudio(false)
                    }
                }
                onProgress(0.95f * (i + 1) / slots.size)
            }
            frameBmp?.recycle()

            if (!cancelled) {
                venc.signalEndOfInputStream()
                drainVideo(true)
                if (useAudio) {
                    var spins = 0
                    while (!audioDone && spins++ < 2000) {
                        if (!audioInputDone) feedAudioChunk()
                        drainAudio(true)
                    }
                }
                success = muxerStarted && videoSampleIndex > 0
            }
            pcmStream?.close()
        } finally {
            try {
                videoCodec?.stop()
            } catch (_: Exception) {
            }
            videoCodec?.release()
            try {
                audioCodec?.stop()
            } catch (_: Exception) {
            }
            audioCodec?.release()
            surface?.release()
            try {
                if (muxerStarted) muxerRef?.stop()
            } catch (_: Exception) {
                success = false
            }
            try {
                muxerRef?.release()
            } catch (_: Exception) {
            }
        }

        if (success) {
            context.contentResolver.openOutputStream(uri)?.use { out ->
                temp.inputStream().use { it.copyTo(out) }
            } ?: run { success = false }
        }
        temp.delete()
        if (!success) Exporters.deleteQuietly(context, uri)
        onProgress(1f)
        success
    }
}
