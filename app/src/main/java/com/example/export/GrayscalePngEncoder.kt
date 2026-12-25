package com.example.export

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater

/**
 * Pure Kotlin RFC-2083 PNG encoder for true 16-bit grayscale depth PNGs (millimeters)
 * and 8-bit grayscale confidence PNGs. Android's Bitmap.compress does not support
 * 16-bit single-channel PNGs, so encoding directly guarantees exact lossless depth output.
 */
object GrayscalePngEncoder {

    private val PNG_SIGNATURE = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    )

    /**
     * Encodes a [width] x [height] unsigned 16-bit depth map (in millimeters) as a
     * standard 16-bit grayscale PNG (color type 0, bit depth 16, big-endian per PNG spec).
     */
    fun encode16BitGrayscale(width: Int, height: Int, depthMm: ShortArray): ByteArray {
        require(width > 0 && height > 0) { "Dimensions must be positive" }
        require(depthMm.size >= width * height) { "Depth buffer too small" }

        val rowBytes = width * 2 + 1 // 1 filter byte + 2 bytes per pixel
        val raw = ByteArray(rowBytes * height)
        var dst = 0
        var src = 0
        for (y in 0 until height) {
            raw[dst++] = 0 // Filter type 0 (None)
            for (x in 0 until width) {
                val value = depthMm[src++].toInt() and 0xFFFF
                raw[dst++] = ((value ushr 8) and 0xFF).toByte() // Big-endian high byte
                raw[dst++] = (value and 0xFF).toByte()         // Big-endian low byte
            }
        }
        return buildPng(width, height, bitDepth = 16, rawScanlines = raw)
    }

    /**
     * Encodes a [width] x [height] 8-bit confidence map as a standard 8-bit grayscale PNG
     * (color type 0, bit depth 8).
     */
    fun encode8BitGrayscale(width: Int, height: Int, values: ByteArray): ByteArray {
        require(width > 0 && height > 0) { "Dimensions must be positive" }
        require(values.size >= width * height) { "Confidence buffer too small" }

        val rowBytes = width + 1 // 1 filter byte + 1 byte per pixel
        val raw = ByteArray(rowBytes * height)
        var dst = 0
        var src = 0
        for (y in 0 until height) {
            raw[dst++] = 0 // Filter type 0 (None)
            System.arraycopy(values, src, raw, dst, width)
            src += width
            dst += width
        }
        return buildPng(width, height, bitDepth = 8, rawScanlines = raw)
    }

    private fun buildPng(
        width: Int,
        height: Int,
        bitDepth: Int,
        rawScanlines: ByteArray,
    ): ByteArray {
        val out = ByteArrayOutputStream(rawScanlines.size / 2 + 128)
        val dos = DataOutputStream(out)
        dos.write(PNG_SIGNATURE)

        // IHDR chunk (13 bytes)
        val ihdr = ByteArrayOutputStream(13)
        val ihdrData = DataOutputStream(ihdr)
        ihdrData.writeInt(width)
        ihdrData.writeInt(height)
        ihdrData.writeByte(bitDepth)
        ihdrData.writeByte(0) // Color type 0: Grayscale
        ihdrData.writeByte(0) // Compression method 0 (zlib)
        ihdrData.writeByte(0) // Filter method 0
        ihdrData.writeByte(0) // Interlace method 0 (none)
        writeChunk(dos, "IHDR", ihdr.toByteArray())

        // IDAT chunk (zlib-compressed scanlines)
        val compressed = zlibCompress(rawScanlines)
        writeChunk(dos, "IDAT", compressed)

        // IEND chunk
        writeChunk(dos, "IEND", ByteArray(0))
        dos.flush()
        return out.toByteArray()
    }

    private fun zlibCompress(input: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.BEST_SPEED)
        try {
            deflater.setInput(input)
            deflater.finish()
            val out = ByteArrayOutputStream(input.size / 2 + 64)
            val buffer = ByteArray(8192)
            while (!deflater.finished()) {
                val count = deflater.deflate(buffer)
                if (count > 0) {
                    out.write(buffer, 0, count)
                }
            }
            return out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private fun writeChunk(dos: DataOutputStream, type: String, data: ByteArray) {
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        dos.writeInt(data.size)
        dos.write(typeBytes)
        dos.write(data)
        val crc = CRC32()
        crc.update(typeBytes)
        crc.update(data)
        dos.writeInt(crc.value.toInt())
    }

    data class DecodedPng16(
        val width: Int,
        val height: Int,
        val depthMm: ShortArray,
    )

    data class DecodedPng8(
        val width: Int,
        val height: Int,
        val values: ByteArray,
    )

    /**
     * Decodes a 16-bit grayscale PNG (color type 0, bit depth 16, big-endian) into
     * exact unsigned 16-bit millimeter depth values.
     */
    fun decode16BitGrayscale(pngBytes: ByteArray): DecodedPng16? {
        val parsed = parsePng(pngBytes) ?: return null
        if (parsed.bitDepth != 16 || parsed.colorType != 0) return null
        val w = parsed.width
        val h = parsed.height
        val bpp = 2
        val stride = w * bpp
        val raw = unfilterScanlines(parsed.inflated, w, h, bpp) ?: return null
        val out = ShortArray(w * h)
        var dst = 0
        for (y in 0 until h) {
            val rowOff = y * stride
            for (x in 0 until w) {
                val hi = raw[rowOff + x * 2].toInt() and 0xFF
                val lo = raw[rowOff + x * 2 + 1].toInt() and 0xFF
                out[dst++] = ((hi shl 8) or lo).toShort()
            }
        }
        return DecodedPng16(w, h, out)
    }

    /**
     * Decodes an 8-bit grayscale PNG (color type 0, bit depth 8) into exact confidence bytes.
     */
    fun decode8BitGrayscale(pngBytes: ByteArray): DecodedPng8? {
        val parsed = parsePng(pngBytes) ?: return null
        if (parsed.bitDepth != 8 || parsed.colorType != 0) return null
        val w = parsed.width
        val h = parsed.height
        val raw = unfilterScanlines(parsed.inflated, w, h, bpp = 1) ?: return null
        return DecodedPng8(w, h, raw)
    }

    private data class ParsedPng(
        val width: Int,
        val height: Int,
        val bitDepth: Int,
        val colorType: Int,
        val inflated: ByteArray,
    )

    private fun parsePng(bytes: ByteArray): ParsedPng? {
        if (bytes.size < 33) return null
        for (i in PNG_SIGNATURE.indices) {
            if (bytes[i] != PNG_SIGNATURE[i]) return null
        }
        var pos = 8
        var width = 0
        var height = 0
        var bitDepth = 0
        var colorType = -1
        val idatOut = ByteArrayOutputStream()

        while (pos + 12 <= bytes.size) {
            val length = readIntBE(bytes, pos)
            pos += 4
            if (length < 0 || pos + 4 + length + 4 > bytes.size) return null
            val type = String(bytes, pos, 4, Charsets.US_ASCII)
            pos += 4
            when (type) {
                "IHDR" -> {
                    if (length < 13) return null
                    width = readIntBE(bytes, pos)
                    height = readIntBE(bytes, pos + 4)
                    bitDepth = bytes[pos + 8].toInt() and 0xFF
                    colorType = bytes[pos + 9].toInt() and 0xFF
                }
                "IDAT" -> {
                    idatOut.write(bytes, pos, length)
                }
                "IEND" -> {
                    break
                }
            }
            pos += length + 4 // skip data + CRC
        }

        if (width <= 0 || height <= 0 || colorType < 0) return null
        val compressed = idatOut.toByteArray()
        if (compressed.isEmpty()) return null

        val inflated = zlibDecompress(compressed) ?: return null
        return ParsedPng(width, height, bitDepth, colorType, inflated)
    }

    private fun zlibDecompress(compressed: ByteArray): ByteArray? {
        val inflater = java.util.zip.Inflater()
        return try {
            inflater.setInput(compressed)
            val out = ByteArrayOutputStream(compressed.size * 2)
            val buf = ByteArray(8192)
            while (!inflater.finished()) {
                val n = inflater.inflate(buf)
                if (n > 0) {
                    out.write(buf, 0, n)
                } else if (inflater.needsInput() || inflater.needsDictionary()) {
                    break
                }
            }
            out.toByteArray()
        } catch (_: Exception) {
            null
        } finally {
            inflater.end()
        }
    }

    private fun unfilterScanlines(
        inflated: ByteArray,
        width: Int,
        height: Int,
        bpp: Int,
    ): ByteArray? {
        val stride = width * bpp
        val expectedIn = (stride + 1) * height
        if (inflated.size < expectedIn) return null
        val out = ByteArray(stride * height)

        for (y in 0 until height) {
            val inRow = y * (stride + 1)
            val filterType = inflated[inRow].toInt() and 0xFF
            val outRow = y * stride
            val prevRow = (y - 1) * stride

            for (x in 0 until stride) {
                val rawByte = inflated[inRow + 1 + x].toInt() and 0xFF
                val a = if (x >= bpp) out[outRow + x - bpp].toInt() and 0xFF else 0
                val b = if (y > 0) out[prevRow + x].toInt() and 0xFF else 0
                val c = if (x >= bpp && y > 0) out[prevRow + x - bpp].toInt() and 0xFF else 0

                val recon = when (filterType) {
                    0 -> rawByte
                    1 -> (rawByte + a) and 0xFF
                    2 -> (rawByte + b) and 0xFF
                    3 -> (rawByte + ((a + b) ushr 1)) and 0xFF
                    4 -> (rawByte + paethPredictor(a, b, c)) and 0xFF
                    else -> return null
                }
                out[outRow + x] = recon.toByte()
            }
        }
        return out
    }

    private fun paethPredictor(a: Int, b: Int, c: Int): Int {
        val p = a + b - c
        val pa = kotlin.math.abs(p - a)
        val pb = kotlin.math.abs(p - b)
        val pc = kotlin.math.abs(p - c)
        return when {
            pa <= pb && pa <= pc -> a
            pb <= pc -> b
            else -> c
        }
    }

    private fun readIntBE(b: ByteArray, offset: Int): Int {
        return ((b[offset].toInt() and 0xFF) shl 24) or
            ((b[offset + 1].toInt() and 0xFF) shl 16) or
            ((b[offset + 2].toInt() and 0xFF) shl 8) or
            (b[offset + 3].toInt() and 0xFF)
    }
}
