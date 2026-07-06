package com.animo.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.io.File

/**
 * Streams a project's decoded PCM through AudioTrack, re-looped to the
 * animation length: the feeder thread writes exactly [loopFrames] frames per
 * loop (truncating a longer song, zero-padding a shorter one), so
 * getPlaybackHeadPosition() is a drift-proof master clock for the whole
 * looping playback — the only reliable sync source on a slow device.
 */
class PcmAudioPlayer(
    private val pcmFile: File,
    private val sampleRate: Int,
    private val channels: Int
) {
    private var track: AudioTrack? = null
    private var feeder: Thread? = null

    @Volatile
    private var running = false

    /** Seconds of audio actually played — the playback master clock. */
    val positionSeconds: Double
        get() {
            val t = track ?: return 0.0
            // Head position is an unsigned 32-bit frame count.
            val frames = t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
            return frames.toDouble() / sampleRate
        }

    fun start(loopFrames: Long) {
        stop()
        val channelMask =
            if (channels >= 2) AudioFormat.CHANNEL_OUT_STEREO
            else AudioFormat.CHANNEL_OUT_MONO
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(channelMask)
                    .build()
            )
            .setBufferSizeInBytes((minBuf * 2).coerceAtLeast(16 * 1024))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        track = t
        running = true
        t.play()

        val bytesPerPcmFrame = 2 * channels
        val loopBytes = loopFrames * bytesPerPcmFrame
        val thread = Thread {
            val buf = ByteArray(8192)
            while (running) {
                var written = 0L
                try {
                    pcmFile.inputStream().use { stream ->
                        while (running && written < loopBytes) {
                            val want = minOf(buf.size.toLong(), loopBytes - written).toInt()
                            val n = stream.read(buf, 0, want)
                            if (n <= 0) return@use
                            var off = 0
                            while (running && off < n) {
                                val w = t.write(buf, off, n - off)
                                if (w <= 0) {
                                    running = false
                                    return@use
                                }
                                off += w
                            }
                            written += n
                        }
                    }
                } catch (_: Exception) {
                    running = false
                }
                // Animation longer than the song: pad the loop with silence.
                java.util.Arrays.fill(buf, 0)
                while (running && written < loopBytes) {
                    val want = minOf(buf.size.toLong(), loopBytes - written).toInt()
                    val w = t.write(buf, 0, want)
                    if (w <= 0) break
                    written += w
                }
            }
        }
        thread.isDaemon = true
        feeder = thread
        thread.start()
    }

    fun stop() {
        running = false
        val t = track
        track = null
        if (t != null) {
            // Releasing unblocks a feeder stuck in a blocking write.
            try {
                t.pause()
                t.flush()
            } catch (_: Exception) {
            }
            t.release()
        }
        try {
            feeder?.join(500)
        } catch (_: InterruptedException) {
        }
        feeder = null
    }
}
