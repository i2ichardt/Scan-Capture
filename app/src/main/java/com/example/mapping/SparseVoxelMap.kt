package com.example.mapping

import com.example.capture.ImageProcessing
import com.example.data.PoseData
import com.example.data.ScanSettings
import com.example.export.CameraIntrinsicsData
import com.example.export.PlyVertex
import java.nio.FloatBuffer
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.sqrt

enum class CoverageStatus {
    RED,
    YELLOW,
    GREEN,
}

data class TopDownCell(
    val xMeters: Float,
    val zMeters: Float,
    val status: CoverageStatus,
)

data class MapPin(
    val id: Long,
    val xMeters: Float,
    val yMeters: Float,
    val zMeters: Float,
    val label: String,
)

data class TopDownMapSnapshot(
    val cells: List<TopDownCell>,
    val pathPoints: List<Pair<Float, Float>>, // (x, z)
    val cameraX: Float,
    val cameraZ: Float,
    val cameraForwardX: Float,
    val cameraForwardZ: Float,
    val pins: List<MapPin>,
    val redCount: Int,
    val yellowCount: Int,
    val greenCount: Int,
)

/**
 * Thread-safe sparse 10 cm voxel grid storing observed surfaces in ARCore world coordinates.
 * Tracks per voxel:
 * - number of saved photos that observed it
 * - number of distinct viewing directions (>= 10 degrees apart)
 * - closest observation distance in meters
 * - averaged RGB color from the live camera image (for points.ply)
 */
class SparseVoxelMap(
    val voxelSizeMeters: Float = 0.10f,
    private val maxVoxels: Int = 220_000,
) {
    private val invVoxelSize = 1.0f / voxelSizeMeters

    private class VoxelCell(
        val ix: Int,
        val iy: Int,
        val iz: Int,
        val cx: Float,
        val cy: Float,
        val cz: Float,
    ) {
        var savedPhotoCount: Int = 0
        var lastPhotoNumber: Int = -1
        var closestDistanceMeters: Float = Float.POSITIVE_INFINITY
        var dirCount: Int = 0
        val dirs = FloatArray(MAX_TRACKED_DIRECTIONS * 3)
        var rSum: Long = 0
        var gSum: Long = 0
        var bSum: Long = 0
        var colorCount: Int = 0

        fun addColor(rgb: Int) {
            if (colorCount < 1000) {
                rSum += (rgb ushr 16) and 0xFF
                gSum += (rgb ushr 8) and 0xFF
                bSum += rgb and 0xFF
                colorCount++
            }
        }

        fun addSavedObservation(
            photoNumber: Int,
            vx: Float,
            vy: Float,
            vz: Float,
            distMeters: Float,
        ) {
            if (distMeters < closestDistanceMeters) {
                closestDistanceMeters = distMeters
            }
            if (photoNumber != lastPhotoNumber) {
                savedPhotoCount++
                lastPhotoNumber = photoNumber
            }
            // Check viewing direction separation (>= 10 degrees => dot <= cos(10 deg))
            if (dirCount < MAX_TRACKED_DIRECTIONS) {
                var tooClose = false
                for (i in 0 until dirCount) {
                    val base = i * 3
                    val dot = dirs[base] * vx + dirs[base + 1] * vy + dirs[base + 2] * vz
                    if (dot > COS_10_DEGREES) {
                        tooClose = true
                        break
                    }
                }
                if (!tooClose) {
                    val base = dirCount * 3
                    dirs[base] = vx
                    dirs[base + 1] = vy
                    dirs[base + 2] = vz
                    dirCount++
                }
            }
        }

        fun status(minPhotos: Int, minDirections: Int, maxDistanceMeters: Float): CoverageStatus {
            return when {
                savedPhotoCount >= minPhotos &&
                    dirCount >= minDirections &&
                    closestDistanceMeters <= maxDistanceMeters -> CoverageStatus.GREEN
                savedPhotoCount >= 2 -> CoverageStatus.YELLOW
                else -> CoverageStatus.RED
            }
        }
    }

    private val lock = Any()
    private val voxels = HashMap<Long, VoxelCell>(16_384)
    private var version: Long = 0L

    fun getVersion(): Long = synchronized(lock) { version }

    fun getVoxelCount(): Int = synchronized(lock) { voxels.size }

    fun clear() {
        synchronized(lock) {
            voxels.clear()
            version++
        }
    }

    /**
     * Integrates a NEW Raw Depth frame + Confidence map into the sparse 10 cm voxel grid.
     * - Ignores depth == 0, depth > maxDepthMeters, and confidence < minConfidence.
     * - If [savedPhotoNumber] is non-null, counts this frame as a saved-photo observation
     *   (incrementing savedPhotoCount, checking 10-degree direction separation, updating closest distance).
     * - If [savedPhotoNumber] is null (live preview only), adds newly seen surfaces as RED so the user
     *   immediately sees live geometry without faking saved-photo coverage.
     */
    fun integrateRawDepth(
        depthMm: ShortArray,
        confidence: ByteArray,
        depthWidth: Int,
        depthHeight: Int,
        depthIntrinsics: CameraIntrinsicsData,
        cameraPose: PoseData,
        minConfidence: Int,
        maxDepthMeters: Float,
        savedPhotoNumber: Int?,
        nv21Color: ByteArray? = null,
        colorWidth: Int = 0,
        colorHeight: Int = 0,
        stride: Int = if (savedPhotoNumber != null) 2 else 3,
    ): Int {
        if (depthWidth <= 0 || depthHeight <= 0) return 0
        val maxDepthMm = (maxDepthMeters * 1000f).toInt().coerceAtMost(65_535)
        val fx = depthIntrinsics.flX
        val fy = depthIntrinsics.flY
        val cx = depthIntrinsics.cx
        val cy = depthIntrinsics.cy
        if (fx <= 0f || fy <= 0f) return 0

        val worldPt = FloatArray(3)
        var addedVoxels = 0
        val hasColor = nv21Color != null && colorWidth > 0 && colorHeight > 0

        synchronized(lock) {
            var v = 0
            while (v < depthHeight) {
                val rowOffset = v * depthWidth
                var u = 0
                while (u < depthWidth) {
                    val idx = rowOffset + u
                    val conf = confidence[idx].toInt() and 0xFF
                    if (conf >= minConfidence) {
                        val dMm = depthMm[idx].toInt() and 0xFFFF
                        if (dMm in 150..maxDepthMm) {
                            val zMeters = dMm * 0.001f
                            // OpenGL camera coordinates: +X right, +Y up, looking down -Z
                            val camX = (u - cx) * zMeters / fx
                            val camY = -(v - cy) * zMeters / fy
                            val camZ = -zMeters

                            cameraPose.transformPoint(camX, camY, camZ, worldPt)
                            val wx = worldPt[0]
                            val wy = worldPt[1]
                            val wz = worldPt[2]

                            val ix = floor(wx * invVoxelSize).toInt()
                            val iy = floor(wy * invVoxelSize).toInt()
                            val iz = floor(wz * invVoxelSize).toInt()
                            val key = packKey(ix, iy, iz)

                            var cell = voxels[key]
                            if (cell == null) {
                                if (voxels.size < maxVoxels) {
                                    cell = VoxelCell(
                                        ix = ix,
                                        iy = iy,
                                        iz = iz,
                                        cx = (ix + 0.5f) * voxelSizeMeters,
                                        cy = (iy + 0.5f) * voxelSizeMeters,
                                        cz = (iz + 0.5f) * voxelSizeMeters,
                                    )
                                    voxels[key] = cell
                                    addedVoxels++
                                }
                            }
                            if (cell != null) {
                                if (hasColor) {
                                    val cu = (u * colorWidth) / depthWidth
                                    val cv = (v * colorHeight) / depthHeight
                                    val rgb = ImageProcessing.sampleRgbFromNv21(
                                        nv21Color!!, colorWidth, colorHeight, cu, cv
                                    )
                                    cell.addColor(rgb)
                                }
                                if (savedPhotoNumber != null) {
                                    val dx = cameraPose.tx - cell.cx
                                    val dy = cameraPose.ty - cell.cy
                                    val dz = cameraPose.tz - cell.cz
                                    val dist = sqrt(dx * dx + dy * dy + dz * dz)
                                    if (dist > 0.05f) {
                                        val invDist = 1f / dist
                                        cell.addSavedObservation(
                                            photoNumber = savedPhotoNumber,
                                            vx = dx * invDist,
                                            vy = dy * invDist,
                                            vz = dz * invDist,
                                            distMeters = dist,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    u += stride
                }
                v += stride
            }
            if (addedVoxels > 0 || savedPhotoNumber != null) {
                version++
            }
        }
        return addedVoxels
    }

    /**
     * Fallback surface mapping using ARCore sparse feature PointCloud when Raw Depth
     * is not supported on the device.
     */
    fun integrateFeaturePoints(
        pointsBuffer: FloatBuffer,
        cameraPose: PoseData,
        maxDepthMeters: Float,
        savedPhotoNumber: Int?,
    ): Int {
        val count = pointsBuffer.remaining() / 4
        if (count <= 0) return 0
        var addedVoxels = 0
        synchronized(lock) {
            val startPos = pointsBuffer.position()
            for (i in 0 until count) {
                val base = startPos + i * 4
                val wx = pointsBuffer.get(base)
                val wy = pointsBuffer.get(base + 1)
                val wz = pointsBuffer.get(base + 2)
                val conf = pointsBuffer.get(base + 3)
                if (conf < 0.35f) continue

                val dx = cameraPose.tx - wx
                val dy = cameraPose.ty - wy
                val dz = cameraPose.tz - wz
                val dist = sqrt(dx * dx + dy * dy + dz * dz)
                if (dist < 0.15f || dist > maxDepthMeters) continue

                val ix = floor(wx * invVoxelSize).toInt()
                val iy = floor(wy * invVoxelSize).toInt()
                val iz = floor(wz * invVoxelSize).toInt()
                val key = packKey(ix, iy, iz)

                var cell = voxels[key]
                if (cell == null && voxels.size < maxVoxels) {
                    cell = VoxelCell(
                        ix = ix,
                        iy = iy,
                        iz = iz,
                        cx = (ix + 0.5f) * voxelSizeMeters,
                        cy = (iy + 0.5f) * voxelSizeMeters,
                        cz = (iz + 0.5f) * voxelSizeMeters,
                    )
                    voxels[key] = cell
                    addedVoxels++
                }
                if (cell != null) {
                    if (cell.colorCount == 0) {
                        cell.addColor(0xD0D8E0)
                    }
                    if (savedPhotoNumber != null) {
                        val invDist = 1f / dist
                        cell.addSavedObservation(
                            photoNumber = savedPhotoNumber,
                            vx = dx * invDist,
                            vy = dy * invDist,
                            vz = dz * invDist,
                            distMeters = dist,
                        )
                    }
                }
            }
            if (addedVoxels > 0 || savedPhotoNumber != null) {
                version++
            }
        }
        return addedVoxels
    }

    /**
     * Direct unit-testable observation helper for adding a known 3D surface point.
     */
    fun observeWorldPoint(
        wx: Float,
        wy: Float,
        wz: Float,
        cameraPose: PoseData,
        savedPhotoNumber: Int?,
        rgb: Int = 0xCCCCCC,
    ) {
        val ix = floor(wx * invVoxelSize).toInt()
        val iy = floor(wy * invVoxelSize).toInt()
        val iz = floor(wz * invVoxelSize).toInt()
        val key = packKey(ix, iy, iz)
        synchronized(lock) {
            var cell = voxels[key]
            if (cell == null && voxels.size < maxVoxels) {
                cell = VoxelCell(
                    ix = ix,
                    iy = iy,
                    iz = iz,
                    cx = (ix + 0.5f) * voxelSizeMeters,
                    cy = (iy + 0.5f) * voxelSizeMeters,
                    cz = (iz + 0.5f) * voxelSizeMeters,
                )
                voxels[key] = cell
            }
            if (cell != null) {
                cell.addColor(rgb)
                if (savedPhotoNumber != null) {
                    val dx = cameraPose.tx - cell.cx
                    val dy = cameraPose.ty - cell.cy
                    val dz = cameraPose.tz - cell.cz
                    val dist = sqrt(dx * dx + dy * dy + dz * dz)
                    if (dist > 0.01f) {
                        val invDist = 1f / dist
                        cell.addSavedObservation(
                            photoNumber = savedPhotoNumber,
                            vx = dx * invDist,
                            vy = dy * invDist,
                            vz = dz * invDist,
                            distMeters = dist,
                        )
                    }
                }
                version++
            }
        }
    }

    fun getStatusAt(wx: Float, wy: Float, wz: Float, settings: ScanSettings): CoverageStatus? {
        val ix = floor(wx * invVoxelSize).toInt()
        val iy = floor(wy * invVoxelSize).toInt()
        val iz = floor(wz * invVoxelSize).toInt()
        synchronized(lock) {
            return voxels[packKey(ix, iy, iz)]?.status(
                settings.greenMinPhotos,
                settings.greenMinDirections,
                settings.greenMaxDistanceMeters,
            )
        }
    }

    /**
     * Builds an interleaved FloatArray [x, y, z, r, g, b, a, ...] for the OpenGL 3D live overlay.
     * Subsamples cleanly only if voxel count exceeds [maxRenderedPoints] so rendering stays 60fps.
     */
    fun buildGlVertexSnapshot(
        settings: ScanSettings,
        maxRenderedPoints: Int = 80_000,
    ): Pair<FloatArray, Int> {
        synchronized(lock) {
            val total = voxels.size
            if (total == 0) return FloatArray(0) to 0
            val step = if (total > maxRenderedPoints) (total / maxRenderedPoints) + 1 else 1
            val outCount = (total + step - 1) / step
            val out = FloatArray(outCount * 7)
            var written = 0
            var idx = 0
            val minPhotos = settings.greenMinPhotos
            val minDirs = settings.greenMinDirections
            val maxDist = settings.greenMaxDistanceMeters

            for (cell in voxels.values) {
                if (idx % step == 0 && written < outCount) {
                    val base = written * 7
                    out[base] = cell.cx
                    out[base + 1] = cell.cy
                    out[base + 2] = cell.cz
                    when (cell.status(minPhotos, minDirs, maxDist)) {
                        CoverageStatus.RED -> {
                            out[base + 3] = 1.00f
                            out[base + 4] = 0.23f
                            out[base + 5] = 0.19f
                            out[base + 6] = 0.65f
                        }
                        CoverageStatus.YELLOW -> {
                            out[base + 3] = 1.00f
                            out[base + 4] = 0.80f
                            out[base + 5] = 0.00f
                            out[base + 6] = 0.65f
                        }
                        CoverageStatus.GREEN -> {
                            out[base + 3] = 0.19f
                            out[base + 4] = 0.82f
                            out[base + 5] = 0.35f
                            out[base + 6] = 0.52f
                        }
                    }
                    written++
                }
                idx++
            }
            return out to written
        }
    }

    /**
     * Projects the 3D sparse voxel grid onto the top-down horizontal X-Z plane for the corner
     * radar minimap and full-screen pinch-zoom map. Unscanned areas are omitted (blank).
     */
    fun buildTopDownSnapshot(
        settings: ScanSettings,
        pathPoints: List<Pair<Float, Float>>,
        cameraPose: PoseData,
        pins: List<MapPin>,
    ): TopDownMapSnapshot {
        val columnStats = HashMap<Long, IntArray>(4096) // [red, yellow, green]
        var totalRed = 0
        var totalYellow = 0
        var totalGreen = 0

        synchronized(lock) {
            val minPhotos = settings.greenMinPhotos
            val minDirs = settings.greenMinDirections
            val maxDist = settings.greenMaxDistanceMeters
            for (cell in voxels.values) {
                val st = cell.status(minPhotos, minDirs, maxDist)
                when (st) {
                    CoverageStatus.RED -> totalRed++
                    CoverageStatus.YELLOW -> totalYellow++
                    CoverageStatus.GREEN -> totalGreen++
                }
                val colKey = pack2DKey(cell.ix, cell.iz)
                val counts = columnStats.getOrPut(colKey) { IntArray(3) }
                when (st) {
                    CoverageStatus.RED -> counts[0]++
                    CoverageStatus.YELLOW -> counts[1]++
                    CoverageStatus.GREEN -> counts[2]++
                }
            }
        }

        val cells = ArrayList<TopDownCell>(columnStats.size)
        for ((colKey, counts) in columnStats) {
            val ix = unpack2DX(colKey)
            val iz = unpack2DZ(colKey)
            val red = counts[0]
            val yellow = counts[1]
            val green = counts[2]
            val sum = red + yellow + green
            val colStatus = when {
                green > 0 && green >= sum * 0.60f -> CoverageStatus.GREEN
                (yellow + green) > 0 && red < sum * 0.55f -> CoverageStatus.YELLOW
                else -> CoverageStatus.RED
            }
            cells.add(
                TopDownCell(
                    xMeters = (ix + 0.5f) * voxelSizeMeters,
                    zMeters = (iz + 0.5f) * voxelSizeMeters,
                    status = colStatus,
                )
            )
        }

        val (fx, _, fz) = cameraPose.forwardVector()
        val fLen = sqrt(fx * fx + fz * fz)
        val nfx = if (fLen > 1e-4f) fx / fLen else 0f
        val nfz = if (fLen > 1e-4f) fz / fLen else -1f

        return TopDownMapSnapshot(
            cells = cells,
            pathPoints = pathPoints,
            cameraX = cameraPose.tx,
            cameraZ = cameraPose.tz,
            cameraForwardX = nfx,
            cameraForwardZ = nfz,
            pins = pins,
            redCount = totalRed,
            yellowCount = totalYellow,
            greenCount = totalGreen,
        )
    }

    /**
     * Exports all observed surface voxels with averaged RGB colors for points.ply.
     */
    fun exportPlyVertices(): List<PlyVertex> {
        synchronized(lock) {
            val list = ArrayList<PlyVertex>(voxels.size)
            for (cell in voxels.values) {
                val c = cell.colorCount
                val r = if (c > 0) (cell.rSum / c).toInt() else 180
                val g = if (c > 0) (cell.gSum / c).toInt() else 180
                val b = if (c > 0) (cell.bSum / c).toInt() else 180
                list.add(PlyVertex(cell.cx, cell.cy, cell.cz, r, g, b))
            }
            return list
        }
    }

    companion object {
        private const val MAX_TRACKED_DIRECTIONS = 12
        private const val COS_10_DEGREES = 0.98480775f // cos(10 deg)
        private const val COORD_BIAS = 1_048_576L
        private const val COORD_MASK = 0x1FFFFFL

        fun packKey(ix: Int, iy: Int, iz: Int): Long {
            val bx = (ix.toLong() + COORD_BIAS) and COORD_MASK
            val by = (iy.toLong() + COORD_BIAS) and COORD_MASK
            val bz = (iz.toLong() + COORD_BIAS) and COORD_MASK
            return (bx shl 42) or (by shl 21) or bz
        }

        private fun pack2DKey(ix: Int, iz: Int): Long {
            val bx = (ix.toLong() + 0x4000_0000L) and 0xFFFF_FFFFL
            val bz = (iz.toLong() + 0x4000_0000L) and 0xFFFF_FFFFL
            return (bx shl 32) or bz
        }

        private fun unpack2DX(key: Long): Int = ((key ushr 32) - 0x4000_0000L).toInt()
        private fun unpack2DZ(key: Long): Int = ((key and 0xFFFF_FFFFL) - 0x4000_0000L).toInt()
    }
}
