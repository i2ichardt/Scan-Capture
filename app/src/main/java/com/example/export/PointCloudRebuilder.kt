package com.example.export

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.example.data.SegmentDirs
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import java.util.Locale
import kotlin.math.floor

data class PointCloudRebuildResult(
    val pointCount: Int,
    val voxelSizeMeters: Double,
)

/**
 * Rebuilds a high-resolution colored point cloud (points.ply) at Stop from the saved
 * 16-bit depth PNGs, 8-bit confidence PNGs, and saved JPEGs using the final anchor-corrected
 * depth poses.
 *
 * - Keeps only confident depth within 5.0 m.
 * - Merges points into a compact primitive open-addressed 2.5 cm voxel grid (one colored point per 2.5 cm).
 * - Processes frames in bounded chunks and recycles downsampled RGB bitmaps immediately so memory stays low.
 * - Streams ASCII PLY directly to disk through a buffered writer.
 */
object PointCloudRebuilder {

    const val VOXEL_SIZE_METERS: Float = 0.025f
    const val MAX_DEPTH_METERS: Float = 5.0f
    const val MIN_DEPTH_MM: Int = 150
    const val MAX_DEPTH_MM: Int = 5000
    const val CHUNK_SIZE: Int = 10

    fun rebuildAndWritePly(
        segmentDirs: SegmentDirs,
        depthRecords: List<DepthFrameRecord>,
        minConfidence: Int,
        fallbackVertices: List<PlyVertex>,
        onProgress: ((progress: Float, label: String) -> Unit)? = null,
    ): PointCloudRebuildResult {
        if (depthRecords.isEmpty()) {
            onProgress?.invoke(0.85f, "Writing points.ply (${fallbackVertices.size} pts)…")
            writeFallbackPly(segmentDirs, fallbackVertices)
            onProgress?.invoke(1.0f, "Saved ${fallbackVertices.size} points")
            return PointCloudRebuildResult(
                pointCount = fallbackVertices.size,
                voxelSizeMeters = 0.10,
            )
        }

        val grid = CompactVoxelAccumulator(
            voxelSizeMeters = VOXEL_SIZE_METERS,
            initialCapacity = 65_536,
            maxVoxels = 1_400_000,
        )

        val total = depthRecords.size
        var processed = 0
        val chunks = depthRecords.chunked(CHUNK_SIZE)

        for (chunk in chunks) {
            for (rec in chunk) {
                integrateSingleSavedDepthFrame(
                    segmentDirs = segmentDirs,
                    record = rec,
                    minConfidence = minConfidence,
                    grid = grid,
                )
                processed++
                val frac = (processed.toFloat() / total.toFloat()) * 0.85f
                onProgress?.invoke(
                    frac,
                    "Rebuilding 2.5 cm cloud ($processed / $total)…",
                )
            }
        }

        val pointCount = grid.size
        if (pointCount == 0 && fallbackVertices.isNotEmpty()) {
            onProgress?.invoke(0.90f, "Writing points.ply (${fallbackVertices.size} pts)…")
            writeFallbackPly(segmentDirs, fallbackVertices)
            onProgress?.invoke(1.0f, "Saved ${fallbackVertices.size} points")
            return PointCloudRebuildResult(
                pointCount = fallbackVertices.size,
                voxelSizeMeters = 0.10,
            )
        }

        onProgress?.invoke(0.90f, "Writing points.ply ($pointCount pts)…")
        val written = streamGridToPly(segmentDirs, grid)
        onProgress?.invoke(1.0f, "Saved $written points (2.5 cm)")
        return PointCloudRebuildResult(
            pointCount = written,
            voxelSizeMeters = VOXEL_SIZE_METERS.toDouble(),
        )
    }

    private fun integrateSingleSavedDepthFrame(
        segmentDirs: SegmentDirs,
        record: DepthFrameRecord,
        minConfidence: Int,
        grid: CompactVoxelAccumulator,
    ) {
        val baseName = NerfstudioFormatters.frameBaseName(record.frameNumber)
        val depthBytes = segmentDirs.depthDir.openInputStream("$baseName.png")?.use { it.readBytes() }
            ?: return
        val confBytes = segmentDirs.confidenceDir.openInputStream("$baseName.png")?.use { it.readBytes() }
            ?: return

        val decodedDepth = GrayscalePngEncoder.decode16BitGrayscale(depthBytes) ?: return
        val decodedConf = GrayscalePngEncoder.decode8BitGrayscale(confBytes) ?: return
        if (decodedDepth.width != decodedConf.width || decodedDepth.height != decodedConf.height) {
            return
        }

        // Decode downsampled RGB JPEG (inSampleSize = 4 keeps RAM tiny ~500 KB while exceeding Raw Depth res)
        var bitmap: Bitmap? = null
        var rgbPixels: IntArray? = null
        var rgbWidth = 0
        var rgbHeight = 0
        try {
            segmentDirs.imagesDir.openInputStream("$baseName.jpg")?.use { stream ->
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = 4
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                bitmap = BitmapFactory.decodeStream(stream, null, opts)
            }
            val bmp = bitmap
            if (bmp != null && bmp.width > 0 && bmp.height > 0) {
                rgbWidth = bmp.width
                rgbHeight = bmp.height
                val pix = IntArray(rgbWidth * rgbHeight)
                bmp.getPixels(pix, 0, rgbWidth, 0, 0, rgbWidth, rgbHeight)
                rgbPixels = pix
            }
        } catch (_: Exception) {
            // Fall back to neutral color if JPEG could not be decoded
        } finally {
            bitmap?.recycle()
        }

        val w = decodedDepth.width
        val h = decodedDepth.height
        val depthMm = decodedDepth.depthMm
        val conf = decodedConf.values
        val intr = record.depthIntrinsics
        if (intr.flX <= 0f || intr.flY <= 0f) return
        val invFlX = 1.0f / intr.flX
        val invFlY = 1.0f / intr.flY
        val pose = record.finalDepthPose

        val outWorld = FloatArray(3)
        for (v in 0 until h) {
            val rowOff = v * w
            val rgbY = if (rgbHeight > 0) ((v * rgbHeight) / h).coerceIn(0, rgbHeight - 1) else 0
            val rgbRowOff = rgbY * rgbWidth

            for (u in 0 until w) {
                val idx = rowOff + u
                val c = conf[idx].toInt() and 0xFF
                if (c < minConfidence) continue

                val mm = depthMm[idx].toInt() and 0xFFFF
                if (mm < MIN_DEPTH_MM || mm > MAX_DEPTH_MM) continue

                val z = mm * 0.001f
                // Exact OpenGL camera-to-world convention matching SparseVoxelMap & Nerfstudio transforms
                val camX = ((u + 0.5f) - intr.cx) * z * invFlX
                val camY = -((v + 0.5f) - intr.cy) * z * invFlY
                val camZ = -z

                pose.transformPoint(camX, camY, camZ, outWorld)

                var r = 180
                var g = 180
                var b = 180
                if (rgbPixels != null && rgbWidth > 0) {
                    val rgbX = ((u * rgbWidth) / w).coerceIn(0, rgbWidth - 1)
                    val argb = rgbPixels[rgbRowOff + rgbX]
                    r = (argb ushr 16) and 0xFF
                    g = (argb ushr 8) and 0xFF
                    b = argb and 0xFF
                }

                grid.addPoint(outWorld[0], outWorld[1], outWorld[2], r, g, b)
            }
        }
    }

    private fun streamGridToPly(
        segmentDirs: SegmentDirs,
        grid: CompactVoxelAccumulator,
    ): Int {
        val outStream = segmentDirs.segmentDir.openOutputStream(
            fileName = "points.ply",
            mimeType = "application/octet-stream",
        ) ?: return 0

        var written = 0
        BufferedWriter(OutputStreamWriter(outStream, Charsets.US_ASCII), 64 * 1024).use { writer ->
            writer.write("ply\n")
            writer.write("format ascii 1.0\n")
            writer.write("element vertex ${grid.size}\n")
            writer.write("property float x\n")
            writer.write("property float y\n")
            writer.write("property float z\n")
            writer.write("property uchar red\n")
            writer.write("property uchar green\n")
            writer.write("property uchar blue\n")
            writer.write("end_header\n")

            grid.forEachVertex { x, y, z, r, g, b ->
                writer.write(String.format(Locale.US, "%.4f %.4f %.4f %d %d %d\n", x, y, z, r, g, b))
                written++
            }
            writer.flush()
        }
        return written
    }

    private fun writeFallbackPly(
        segmentDirs: SegmentDirs,
        vertices: List<PlyVertex>,
    ) {
        val outStream = segmentDirs.segmentDir.openOutputStream(
            fileName = "points.ply",
            mimeType = "application/octet-stream",
        ) ?: return

        BufferedWriter(OutputStreamWriter(outStream, Charsets.US_ASCII), 64 * 1024).use { writer ->
            writer.write("ply\n")
            writer.write("format ascii 1.0\n")
            writer.write("element vertex ${vertices.size}\n")
            writer.write("property float x\n")
            writer.write("property float y\n")
            writer.write("property float z\n")
            writer.write("property uchar red\n")
            writer.write("property uchar green\n")
            writer.write("property uchar blue\n")
            writer.write("end_header\n")

            for (v in vertices) {
                writer.write(
                    String.format(
                        Locale.US,
                        "%.4f %.4f %.4f %d %d %d\n",
                        v.x,
                        v.y,
                        v.z,
                        v.r,
                        v.g,
                        v.b,
                    )
                )
            }
            writer.flush()
        }
    }

    /**
     * Memory-compact primitive open-addressed hash map that merges colored 3D points
     * into one averaged RGB point per [voxelSizeMeters] cell.
     */
    internal class CompactVoxelAccumulator(
        private val voxelSizeMeters: Float,
        initialCapacity: Int = 65_536,
        private val maxVoxels: Int = 1_400_000,
    ) {
        private val invVoxelSize = 1.0f / voxelSizeMeters
        private var capacity = nextPowerOfTwo(initialCapacity.coerceAtLeast(1024))
        private var mask = capacity - 1
        private var growThreshold = (capacity * 0.68f).toInt()

        private var keys = LongArray(capacity) { EMPTY_KEY }
        private var rSum = IntArray(capacity)
        private var gSum = IntArray(capacity)
        private var bSum = IntArray(capacity)
        private var counts = IntArray(capacity)

        var size: Int = 0
            private set

        fun addPoint(wx: Float, wy: Float, wz: Float, r: Int, g: Int, b: Int) {
            val vx = floor(wx * invVoxelSize).toInt()
            val vy = floor(wy * invVoxelSize).toInt()
            val vz = floor(wz * invVoxelSize).toInt()
            val key = packVoxelKey(vx, vy, vz)
            if (key == EMPTY_KEY) return

            var slot = mixHash(key) and mask
            while (true) {
                val existing = keys[slot]
                if (existing == key) {
                    if (counts[slot] < 4096) {
                        rSum[slot] += r
                        gSum[slot] += g
                        bSum[slot] += b
                        counts[slot]++
                    }
                    return
                }
                if (existing == EMPTY_KEY) {
                    if (size >= maxVoxels) return
                    keys[slot] = key
                    rSum[slot] = r
                    gSum[slot] = g
                    bSum[slot] = b
                    counts[slot] = 1
                    size++
                    if (size >= growThreshold && capacity < MAX_CAPACITY) {
                        rehash(capacity shl 1)
                    }
                    return
                }
                slot = (slot + 1) and mask
            }
        }

        inline fun forEachVertex(
            action: (x: Float, y: Float, z: Float, r: Int, g: Int, b: Int) -> Unit,
        ) {
            val kArr = keys
            val rArr = rSum
            val gArr = gSum
            val bArr = bSum
            val cArr = counts
            val vs = voxelSizeMeters
            for (i in kArr.indices) {
                val key = kArr[i]
                if (key == EMPTY_KEY) continue
                val c = cArr[i].coerceAtLeast(1)
                val vx = unpackX(key)
                val vy = unpackY(key)
                val vz = unpackZ(key)
                val wx = (vx + 0.5f) * vs
                val wy = (vy + 0.5f) * vs
                val wz = (vz + 0.5f) * vs
                action(
                    wx,
                    wy,
                    wz,
                    (rArr[i] / c).coerceIn(0, 255),
                    (gArr[i] / c).coerceIn(0, 255),
                    (bArr[i] / c).coerceIn(0, 255),
                )
            }
        }

        private fun rehash(newCapacity: Int) {
            val oldKeys = keys
            val oldR = rSum
            val oldG = gSum
            val oldB = bSum
            val oldC = counts

            val newMask = newCapacity - 1
            val nKeys = LongArray(newCapacity) { EMPTY_KEY }
            val nR = IntArray(newCapacity)
            val nG = IntArray(newCapacity)
            val nB = IntArray(newCapacity)
            val nC = IntArray(newCapacity)

            for (i in oldKeys.indices) {
                val k = oldKeys[i]
                if (k == EMPTY_KEY) continue
                var slot = mixHash(k) and newMask
                while (nKeys[slot] != EMPTY_KEY) {
                    slot = (slot + 1) and newMask
                }
                nKeys[slot] = k
                nR[slot] = oldR[i]
                nG[slot] = oldG[i]
                nB[slot] = oldB[i]
                nC[slot] = oldC[i]
            }

            capacity = newCapacity
            mask = newMask
            growThreshold = (newCapacity * 0.68f).toInt()
            keys = nKeys
            rSum = nR
            gSum = nG
            bSum = nB
            counts = nC
        }

        companion object {
            private const val EMPTY_KEY = Long.MIN_VALUE
            private const val MAX_CAPACITY = 1 shl 21 // 2,097,152 slots (~42 MB peak)
            private const val MASK_21 = (1L shl 21) - 1L
            private const val SIGN_BIT_21 = 1L shl 20
            private const val OFFSET_21 = 1 shl 20

            private fun nextPowerOfTwo(v: Int): Int {
                var p = 1
                while (p < v && p < MAX_CAPACITY) p = p shl 1
                return p
            }

            fun packVoxelKey(vx: Int, vy: Int, vz: Int): Long {
                val px = (vx + OFFSET_21).toLong() and MASK_21
                val py = (vy + OFFSET_21).toLong() and MASK_21
                val pz = (vz + OFFSET_21).toLong() and MASK_21
                return (px shl 42) or (py shl 21) or pz
            }

            fun unpackX(key: Long): Int = (((key ushr 42) and MASK_21) - SIGN_BIT_21).toInt()
            fun unpackY(key: Long): Int = (((key ushr 21) and MASK_21) - SIGN_BIT_21).toInt()
            fun unpackZ(key: Long): Int = ((key and MASK_21) - SIGN_BIT_21).toInt()

            private fun mixHash(key: Long): Int {
                var z = key
                z = (z xor (z ushr 33)) * -0xae502812aa7333L
                z = (z xor (z ushr 33)) * -0x3b314601e57a13adL
                z = z xor (z ushr 33)
                return z.toInt()
            }
        }
    }
}
