package com.animo.export

import android.graphics.Bitmap
import java.io.OutputStream

/**
 * Minimal GIF89a writer: fixed global 6×7×6 uniform palette with
 * Floyd–Steinberg dithering, and standard variable-width LZW. A fixed
 * palette was chosen over an adaptive quantizer (NeuQuant) deliberately:
 * flat-color line art quantizes fine, it is much faster on the target
 * device, and one global color table shared by all frames keeps files small.
 *
 * Not thread-safe. Use once per file: begin() → addFrame()* → finish().
 */
class GifEncoder(
    private val out: OutputStream,
    private val width: Int,
    private val height: Int
) {
    private val palette = IntArray(256)

    init {
        // 6 red × 7 green × 6 blue = 252 entries (green gets the extra level
        // — the eye is most sensitive there); the last 4 slots are grays.
        var i = 0
        for (r in 0..5) for (g in 0..6) for (b in 0..5) {
            palette[i++] = (r * 255 / 5 shl 16) or (g * 255 / 6 shl 8) or (b * 255 / 5)
        }
        palette[252] = 0x202020
        palette[253] = 0x606060
        palette[254] = 0x9F9F9F
        palette[255] = 0xDFDFDF
    }

    private fun quantIndex(r: Int, g: Int, b: Int): Int =
        (r * 6 / 256) * 42 + (g * 7 / 256) * 6 + (b * 6 / 256)

    fun begin(loopForever: Boolean = true) {
        out.write(
            byteArrayOf(
                'G'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(),
                '8'.code.toByte(), '9'.code.toByte(), 'a'.code.toByte()
            )
        )
        writeShort(width)
        writeShort(height)
        out.write(0xF7) // global color table, 8-bit resolution, 256 entries
        out.write(0)    // background color index
        out.write(0)    // pixel aspect ratio
        for (c in palette) {
            out.write((c shr 16) and 0xFF)
            out.write((c shr 8) and 0xFF)
            out.write(c and 0xFF)
        }
        if (loopForever) {
            out.write(0x21)
            out.write(0xFF)
            out.write(11)
            out.write("NETSCAPE2.0".toByteArray(Charsets.US_ASCII))
            out.write(3)
            out.write(1)
            writeShort(0) // 0 = loop forever
            out.write(0)
        }
    }

    /** [delayCs] is the frame delay in hundredths of a second. */
    fun addFrame(bitmap: Bitmap, delayCs: Int) {
        val indices = ditherToIndices(bitmap)
        // Graphic control extension
        out.write(0x21)
        out.write(0xF9)
        out.write(4)
        out.write(0x04) // disposal = keep, no transparency
        writeShort(delayCs.coerceIn(2, 65535))
        out.write(0)
        out.write(0)
        // Image descriptor: full-canvas frame, global palette, no interlace
        out.write(0x2C)
        writeShort(0)
        writeShort(0)
        writeShort(width)
        writeShort(height)
        out.write(0)
        compressLzw(indices)
    }

    fun finish() {
        out.write(0x3B)
        out.flush()
    }

    private fun writeShort(v: Int) {
        out.write(v and 0xFF)
        out.write((v shr 8) and 0xFF)
    }

    /** Floyd–Steinberg dither to palette indices (errors ×16, applied /16). */
    private fun ditherToIndices(bitmap: Bitmap): ByteArray {
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        val indices = ByteArray(width * height)
        var curR = IntArray(width + 2)
        var curG = IntArray(width + 2)
        var curB = IntArray(width + 2)
        var nextR = IntArray(width + 2)
        var nextG = IntArray(width + 2)
        var nextB = IntArray(width + 2)
        for (y in 0 until height) {
            java.util.Arrays.fill(nextR, 0)
            java.util.Arrays.fill(nextG, 0)
            java.util.Arrays.fill(nextB, 0)
            val row = y * width
            for (x in 0 until width) {
                val p = pixels[row + x]
                val r = (((p shr 16) and 0xFF) + curR[x + 1] / 16).coerceIn(0, 255)
                val g = (((p shr 8) and 0xFF) + curG[x + 1] / 16).coerceIn(0, 255)
                val b = ((p and 0xFF) + curB[x + 1] / 16).coerceIn(0, 255)
                val idx = quantIndex(r, g, b)
                indices[row + x] = idx.toByte()
                val c = palette[idx]
                val er = r - ((c shr 16) and 0xFF)
                val eg = g - ((c shr 8) and 0xFF)
                val eb = b - (c and 0xFF)
                curR[x + 2] += er * 7
                curG[x + 2] += eg * 7
                curB[x + 2] += eb * 7
                nextR[x] += er * 3
                nextG[x] += eg * 3
                nextB[x] += eb * 3
                nextR[x + 1] += er * 5
                nextG[x + 1] += eg * 5
                nextB[x + 1] += eb * 5
                nextR[x + 2] += er
                nextG[x + 2] += eg
                nextB[x + 2] += eb
            }
            val tr = curR; curR = nextR; nextR = tr
            val tg = curG; curG = nextG; nextG = tg
            val tb = curB; curB = nextB; nextB = tb
        }
        return indices
    }

    // ── LZW (GIF variant, LSB-first bit packing, 255-byte sub-blocks) ───

    private var bitBuf = 0
    private var bitCount = 0
    private val block = ByteArray(255)
    private var blockLen = 0

    private fun compressLzw(indices: ByteArray) {
        out.write(8) // LZW minimum code size (256-color image)
        val clearCode = 256
        val eofCode = 257
        var nextCode = 258
        var codeSize = 9
        // Key: (prefixCode shl 8) or nextPixelIndex — prefix ≤ 4095 fits.
        val table = HashMap<Int, Int>(1 shl 14)
        bitBuf = 0
        bitCount = 0
        blockLen = 0
        writeCode(clearCode, codeSize)
        var prefix = indices[0].toInt() and 0xFF
        for (i in 1 until indices.size) {
            val k = indices[i].toInt() and 0xFF
            val key = (prefix shl 8) or k
            val found = table[key]
            if (found != null) {
                prefix = found
                continue
            }
            writeCode(prefix, codeSize)
            if (nextCode < 4096) {
                table[key] = nextCode
                nextCode++
                // Decoder grows its table one entry behind and bumps width
                // when the table size hits 2^codeSize — mirror that exactly.
                if (nextCode == (1 shl codeSize) && codeSize < 12) codeSize++
            } else {
                writeCode(clearCode, codeSize)
                table.clear()
                nextCode = 258
                codeSize = 9
            }
            prefix = k
        }
        writeCode(prefix, codeSize)
        writeCode(eofCode, codeSize)
        flushBits()
    }

    private fun writeCode(code: Int, size: Int) {
        bitBuf = bitBuf or (code shl bitCount)
        bitCount += size
        while (bitCount >= 8) {
            block[blockLen++] = (bitBuf and 0xFF).toByte()
            if (blockLen == 255) {
                out.write(255)
                out.write(block, 0, 255)
                blockLen = 0
            }
            bitBuf = bitBuf ushr 8
            bitCount -= 8
        }
    }

    private fun flushBits() {
        if (bitCount > 0) {
            block[blockLen++] = (bitBuf and 0xFF).toByte()
            if (blockLen == 255) {
                out.write(255)
                out.write(block, 0, 255)
                blockLen = 0
            }
            bitBuf = 0
            bitCount = 0
        }
        if (blockLen > 0) {
            out.write(blockLen)
            out.write(block, 0, blockLen)
            blockLen = 0
        }
        out.write(0) // block terminator
    }
}
