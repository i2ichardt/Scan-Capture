package com.example.capture

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

data class FrameQualityMetrics(
    val laplacianVariance: Double,
    val meanLuma: Double,
    val clippedHighFraction: Double = 0.0,
    val crushedLowFraction: Double = 0.0,
)

object ImageProcessing {

    /**
     * Computes Variance of Laplacian (sharpness), mean luminance, and highlight/shadow
     * clipping fractions directly from the Y plane without allocating copies.
     */
    fun computeSharpnessAndLuma(
        yBuffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
    ): FrameQualityMetrics {
        if (width < 16 || height < 16) return FrameQualityMetrics(0.0, 0.0)

        val startX = (width * 0.15f).toInt().coerceAtLeast(2)
        val endX = (width * 0.85f).toInt().coerceAtMost(width - 3)
        val startY = (height * 0.15f).toInt().coerceAtLeast(2)
        val endY = (height * 0.85f).toInt().coerceAtMost(height - 3)
        val step = if (width >= 1600) 5 else 3

        var count = 0L
        var sumLap = 0.0
        var sumLapSq = 0.0
        var sumLuma = 0.0
        var clippedHigh = 0L
        var crushedLow = 0L

        val capacity = yBuffer.limit()
        var y = startY
        while (y < endY) {
            val rowOffset = y * rowStride
            val rowUp = (y - 1) * rowStride
            val rowDown = (y + 1) * rowStride
            var x = startX
            while (x < endX) {
                val idx = rowOffset + x * pixelStride
                val idxDown = rowDown + x * pixelStride
                if (idxDown < capacity && rowUp + x * pixelStride >= 0) {
                    val center = yBuffer.get(idx).toInt() and 0xFF
                    val left = yBuffer.get(idx - pixelStride).toInt() and 0xFF
                    val right = yBuffer.get(idx + pixelStride).toInt() and 0xFF
                    val up = yBuffer.get(rowUp + x * pixelStride).toInt() and 0xFF
                    val down = yBuffer.get(idxDown).toInt() and 0xFF

                    val lap = (4 * center - left - right - up - down).toDouble()
                    sumLap += lap
                    sumLapSq += lap * lap
                    sumLuma += center
                    if (center >= 246) clippedHigh++
                    if (center <= 14) crushedLow++
                    count++
                }
                x += step
            }
            y += step
        }

        if (count == 0L) return FrameQualityMetrics(0.0, 0.0)
        val meanLap = sumLap / count
        val variance = (sumLapSq / count) - (meanLap * meanLap)
        val meanLuma = sumLuma / count
        return FrameQualityMetrics(
            laplacianVariance = variance.coerceAtLeast(0.0),
            meanLuma = meanLuma,
            clippedHighFraction = clippedHigh.toDouble() / count,
            crushedLowFraction = crushedLow.toDouble() / count,
        )
    }

    /**
     * Pure array overload of sharpness & luma calculation for NV21 buffers and JVM unit tests.
     */
    fun computeSharpnessAndLumaFromArray(
        yBytes: ByteArray,
        width: Int,
        height: Int,
    ): FrameQualityMetrics {
        return computeSharpnessAndLuma(
            yBuffer = ByteBuffer.wrap(yBytes),
            width = width,
            height = height,
            rowStride = width,
            pixelStride = 1,
        )
    }

    /**
     * Converts an Android YUV_420_888 Image to tightly packed NV21 bytes with zero rotation,
     * zero cropping, and zero filtering. Must be called before image.close().
     */
    fun yuv420888ToNv21(image: Image): ByteArray {
        val width = image.width
        val height = image.height
        val ySize = width * height
        val nv21 = ByteArray(ySize + ySize / 2)

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuffer = yPlane.buffer
        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer

        val yRowStride = yPlane.rowStride
        val yPixelStride = yPlane.pixelStride

        // Copy Y plane
        if (yPixelStride == 1 && yRowStride == width) {
            yBuffer.position(0)
            yBuffer.get(nv21, 0, ySize)
        } else if (yPixelStride == 1) {
            var dst = 0
            for (row in 0 until height) {
                yBuffer.position(row * yRowStride)
                yBuffer.get(nv21, dst, width)
                dst += width
            }
        } else {
            var dst = 0
            for (row in 0 until height) {
                val base = row * yRowStride
                for (col in 0 until width) {
                    nv21[dst++] = yBuffer.get(base + col * yPixelStride)
                }
            }
        }

        // Copy interleaved VU plane (NV21)
        val uvWidth = width / 2
        val uvHeight = height / 2
        val vRowStride = vPlane.rowStride
        val vPixelStride = vPlane.pixelStride
        val uRowStride = uPlane.rowStride
        val uPixelStride = uPlane.pixelStride

        var dst = ySize
        for (row in 0 until uvHeight) {
            val vRowBase = row * vRowStride
            val uRowBase = row * uRowStride
            for (col in 0 until uvWidth) {
                val vIdx = vRowBase + col * vPixelStride
                val uIdx = uRowBase + col * uPixelStride
                nv21[dst++] = if (vIdx < vBuffer.limit()) vBuffer.get(vIdx) else 128.toByte()
                nv21[dst++] = if (uIdx < uBuffer.limit()) uBuffer.get(uIdx) else 128.toByte()
            }
        }
        return nv21
    }

    /**
     * Encodes an NV21 byte buffer to JPEG at quality 95 with no rotation, cropping, or filters.
     */
    fun encodeNv21ToJpeg95(nv21: ByteArray, width: Int, height: Int): ByteArray {
        val yuvImage = YuvImage(nv21, ImageFormat.NV21, width, height, null)
        val out = ByteArrayOutputStream(width * height / 4)
        yuvImage.compressToJpeg(Rect(0, 0, width, height), 95, out)
        return out.toByteArray()
    }

    /**
     * Extracts 16-bit unsigned millimeter values from ARCore's acquireRawDepthImage16Bits().
     * ARCore Raw Depth stores pure 16-bit little-endian unsigned millimeters per pixel.
     */
    fun extractRawDepth16Bit(depthImage: Image): ShortArray {
        val width = depthImage.width
        val height = depthImage.height
        val plane = depthImage.planes[0]
        val buffer = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val result = ShortArray(width * height)

        var dst = 0
        for (y in 0 until height) {
            val rowBase = y * rowStride
            for (x in 0 until width) {
                val idx = rowBase + x * pixelStride
                val lo = buffer.get(idx).toInt() and 0xFF
                val hi = buffer.get(idx + 1).toInt() and 0xFF
                result[dst++] = ((hi shl 8) or lo).toShort()
            }
        }
        return result
    }

    /**
     * Extracts 8-bit confidence values (0..255) from ARCore's acquireRawDepthConfidenceImage().
     */
    fun extractConfidence8Bit(confImage: Image): ByteArray {
        val width = confImage.width
        val height = confImage.height
        val plane = confImage.planes[0]
        val buffer = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val result = ByteArray(width * height)

        if (pixelStride == 1 && rowStride == width) {
            buffer.position(0)
            buffer.get(result, 0, width * height)
        } else {
            var dst = 0
            for (y in 0 until height) {
                val rowBase = y * rowStride
                for (x in 0 until width) {
                    result[dst++] = buffer.get(rowBase + x * pixelStride)
                }
            }
        }
        return result
    }

    /**
     * Samples RGB (0..255) at pixel (x, y) from an NV21 buffer for colored PLY export.
     */
    fun sampleRgbFromNv21(nv21: ByteArray, width: Int, height: Int, x: Int, y: Int): Int {
        val cx = x.coerceIn(0, width - 1)
        val cy = y.coerceIn(0, height - 1)
        val yVal = nv21[cy * width + cx].toInt() and 0xFF
        val uvIndex = width * height + (cy shr 1) * width + (cx and 0xFFFE)
        val vVal = (nv21[uvIndex].toInt() and 0xFF) - 128
        val uVal = (nv21[uvIndex + 1].toInt() and 0xFF) - 128

        val r = (yVal + (1.370705f * vVal).toInt()).coerceIn(0, 255)
        val g = (yVal - (0.337633f * uVal).toInt() - (0.698001f * vVal).toInt()).coerceIn(0, 255)
        val b = (yVal + (1.732446f * uVal).toInt()).coerceIn(0, 255)
        return (r shl 16) or (g shl 8) or b
    }
}
