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
}
