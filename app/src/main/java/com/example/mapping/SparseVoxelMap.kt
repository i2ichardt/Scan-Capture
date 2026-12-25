package com.example.mapping

import com.example.capture.ImageProcessing
import com.example.data.PoseData
import com.example.data.ScanSettings
import com.example.export.CameraIntrinsicsData
import com.example.export.PlyVertex
import java.nio.FloatBuffer
import kotlin.math.floor
import kotlin.math.max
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
 * - average direction from which it was photographed/seen (for live overlay backface culling)
 * - closest observation distance in meters
 * - averaged RGB color from the live camera image (for points.ply)
 *
 * Hidden voxels are NEVER removed from the map; visibility rules apply strictly to how the
 * live 3D overlay is drawn, while the top-down map and points.ply keep everything from all sides.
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

        // Running average direction from voxel toward camera when photographed
        var photoDirSumX: Float = 0f
        var photoDirSumY: Float = 0f
        var photoDirSumZ: Float = 0f
        var photoDirSamples: Int = 0

        // Fallback average direction from live depth before any saved photo hits this voxel
        var liveDirSumX: Float = 0f
        var liveDirSumY: Float = 0f
        var liveDirSumZ: Float = 0f
        var liveDirSamples: Int = 0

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

        fun addLiveDirection(vx: Float, vy: Float, vz: Float) {
            if (liveDirSamples < 64) {
                liveDirSumX += vx
                liveDirSumY += vy
                liveDirSumZ += vz
                liveDirSamples++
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
                photoDirSumX += vx
                photoDirSumY += vy
                photoDirSumZ += vz
                photoDirSamples++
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

        /**
         * Computes the average unit direction this voxel was photographed (or seen) from.
         * Writes (0, 0, 0) when photographed from many directions so the GPU shader skips
         * the >100-degree backface culling rule for omnidirectional objects (e.g. posts/corners).
         */
        fun writeOverlayDirection(out: FloatArray, offset: Int) {
            if (dirCount >= MANY_DIRECTIONS_SKIP_CULL) {
                out[offset] = 0f
                out[offset + 1] = 0f
                out[offset + 2] = 0f
                return
            }

            val sx: Float
            val sy: Float
            val sz: Float
            val count: Int
            if (photoDirSamples > 0) {
                sx = photoDirSumX
                sy = photoDirSumY
                sz = photoDirSumZ
                count = photoDirSamples
            } else {
                sx = liveDirSumX
                sy = liveDirSumY
                sz = liveDirSumZ
                count = liveDirSamples
            }

            if (count <= 0) {
                out[offset] = 0f
                out[offset + 1] = 0f
                out[offset + 2] = 0f
                return
            }

            val len = sqrt(sx * sx + sy * sy + sz * sz)
            val meanResultantLength = len / count.toFloat()
            // If directions span very wide opposing angles, skip backface culling too
            if (len < 1e-4f || (count >= 3 && meanResultantLength < WIDE_SPREAD_RESULTANT_THRESHOLD)) {
                out[offset] = 0f
                out[offset + 1] = 0f
                out[offset + 2] = 0f
                return
            }

            val invLen = 1f / len
            out[offset] = sx * invLen
            out[offset + 1] = sy * invLen
            out[offset + 2] = sz * invLen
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
                                val dx = cameraPose.tx - cell.cx
                                val dy = cameraPose.ty - cell.cy
                                val dz = cameraPose.tz - cell.cz
                                val dist = sqrt(dx * dx + dy * dy + dz * dz)
                                if (dist > 0.05f) {
                                    val invDist = 1f / dist
                                    val vx = dx * invDist
                                    val vy = dy * invDist
                                    val vz = dz * invDist
                                    if (savedPhotoNumber != null) {
                                        cell.addSavedObservation(
                                            photoNumber = savedPhotoNumber,
                                            vx = vx,
                                            vy = vy,
                                            vz = vz,
                                            distMeters = dist,
                                        )
                                    } else {
                                        cell.addLiveDirection(vx, vy, vz)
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
                    val invDist = 1f / dist
                    val vx = dx * invDist
                    val vy = dy * invDist
                    val vz = dz * invDist
                    if (savedPhotoNumber != null) {
                        cell.addSavedObservation(
                            photoNumber = savedPhotoNumber,
                            vx = vx,
                            vy = vy,
                            vz = vz,
                            distMeters = dist,
                        )
                    } else {
                        cell.addLiveDirection(vx, vy, vz)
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
                val dx = cameraPose.tx - cell.cx
                val dy = cameraPose.ty - cell.cy
                val dz = cameraPose.tz - cell.cz
                val dist = sqrt(dx * dx + dy * dy + dz * dz)
                if (dist > 0.01f) {
                    val invDist = 1f / dist
                    val vx = dx * invDist
                    val vy = dy * invDist
                    val vz = dz * invDist
                    if (savedPhotoNumber != null) {
                        cell.addSavedObservation(
                            photoNumber = savedPhotoNumber,
                            vx = vx,
                            vy = vy,
                            vz = vz,
                            distMeters = dist,
                        )
                    } else {
                        cell.addLiveDirection(vx, vy, vz)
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
     * Returns the stored overlay average direction (or (0,0,0) when omnidirectional) for testing.
     */
    fun getOverlayDirectionAt(wx: Float, wy: Float, wz: Float): FloatArray? {
        val ix = floor(wx * invVoxelSize).toInt()
        val iy = floor(wy * invVoxelSize).toInt()
        val iz = floor(wz * invVoxelSize).toInt()
        synchronized(lock) {
            val cell = voxels[packKey(ix, iy, iz)] ?: return null
            val out = FloatArray(3)
            cell.writeOverlayDirection(out, 0)
            return out
        }
    }

    /**
     * Compares a new Raw Depth frame against already-mapped 10 cm voxels along camera rays.
     * Used by TrackingJumpDetector to detect when ARCore shifts its map so live depth
     * disagrees with previously scanned surfaces by > 25 cm over most of the overlapping view.
     */
    fun evaluateDepthAgreement(
        depthMm: ShortArray,
        confidence: ByteArray,
        depthWidth: Int,
        depthHeight: Int,
        depthIntrinsics: CameraIntrinsicsData,
        cameraPose: PoseData,
        minConfidence: Int,
        maxDepthMeters: Float = 5.0f,
        toleranceMeters: Float = 0.25f,
        stride: Int = 8,
    ): DepthAgreementResult {
        if (depthWidth <= 0 || depthHeight <= 0) {
            return DepthAgreementResult(0, 0, 0f)
        }
        val fx = depthIntrinsics.flX
        val fy = depthIntrinsics.flY
        val cx = depthIntrinsics.cx
        val cy = depthIntrinsics.cy
        if (fx <= 0f || fy <= 0f) return DepthAgreementResult(0, 0, 0f)

        val maxDepthMm = (maxDepthMeters * 1000f).toInt().coerceAtMost(65_535)
        val worldPt = FloatArray(3)
        var overlapping = 0
        var disagreeing = 0
        val errors = ArrayList<Float>(128)

        synchronized(lock) {
            if (voxels.size < MIN_VOXELS_FOR_DEPTH_AGREEMENT) return DepthAgreementResult(0, 0, 0f)
            var v = 0
            while (v < depthHeight) {
                val rowOffset = v * depthWidth
                var u = 0
                while (u < depthWidth) {
                    val idx = rowOffset + u
                    val conf = confidence[idx].toInt() and 0xFF
                    if (conf >= minConfidence) {
                        val dMm = depthMm[idx].toInt() and 0xFFFF
                        if (dMm in 300..maxDepthMm) {
                            val measuredZ = dMm * 0.001f
                            val unitCamX = (u - cx) / fx
                            val unitCamY = -(v - cy) / fy

                            // Check if any already-mapped voxel lies along this viewing ray
                            var bestHitErr = Float.POSITIVE_INFINITY
                            val minProbe = 0.30f
                            val maxProbe = kotlin.math.min(measuredZ + 0.80f, maxDepthMeters)
                            var probeZ = minProbe
                            while (probeZ <= maxProbe) {
                                cameraPose.transformPoint(
                                    unitCamX * probeZ,
                                    unitCamY * probeZ,
                                    -probeZ,
                                    worldPt,
                                )
                                val ix = floor(worldPt[0] * invVoxelSize).toInt()
                                val iy = floor(worldPt[1] * invVoxelSize).toInt()
                                val iz = floor(worldPt[2] * invVoxelSize).toInt()
                                if (voxels.containsKey(packKey(ix, iy, iz))) {
                                    val err = kotlin.math.abs(measuredZ - probeZ)
                                    if (err < bestHitErr) bestHitErr = err
                                    if (err <= toleranceMeters) break
                                }
                                probeZ += 0.10f
                            }

                            if (bestHitErr.isFinite()) {
                                overlapping++
                                errors.add(bestHitErr)
                                if (bestHitErr > toleranceMeters) {
                                    disagreeing++
                                }
                            }
                        }
                    }
                    u += stride
                }
                v += stride
            }
        }

        val medianErr = if (errors.isEmpty()) {
            0f
        } else {
            errors.sort()
            errors[errors.size / 2]
        }
        return DepthAgreementResult(
            overlappingRays = overlapping,
            disagreeingRays = disagreeing,
            medianAbsErrorMeters = medianErr,
        )
    }

    /**
     * Builds an interleaved FloatArray for GPU instanced rendering (10 floats per voxel):
     * [cx, cy, cz, avgDirX, avgDirY, avgDirZ, r, g, b, statusFlag]
     * where statusFlag is 0.0=RED, 1.0=YELLOW, 2.0=GREEN.
     * avgDir=(0,0,0) tells the shader to skip >100° backface culling (many-direction voxel).
     */
    fun buildGlInstanceSnapshot(
        settings: ScanSettings,
        maxRenderedVoxels: Int = 180_000,
        reuse: FloatArray? = null,
    ): Pair<FloatArray, Int> {
        synchronized(lock) {
            val total = voxels.size
            if (total == 0) return (reuse ?: FloatArray(0)) to 0
            val step = if (total > maxRenderedVoxels) (total / maxRenderedVoxels) + 1 else 1
            val outCount = (total + step - 1) / step
            val neededFloats = outCount * FLOATS_PER_INSTANCE
            // Reuse the caller's scratch array when it is big enough (the renderer calls this
            // several times a second, and a large map needs several MB per snapshot). Grow with
            // 50% headroom so a steadily growing map does not reallocate on every call.
            val out = if (reuse != null && reuse.size >= neededFloats) {
                reuse
            } else {
                FloatArray(neededFloats + neededFloats / 2)
            }
            var written = 0
            var idx = 0
            val minPhotos = settings.greenMinPhotos
            val minDirs = settings.greenMinDirections
            val maxDist = settings.greenMaxDistanceMeters

            for (cell in voxels.values) {
                if (idx % step == 0 && written < outCount) {
                    val base = written * FLOATS_PER_INSTANCE
                    out[base] = cell.cx
                    out[base + 1] = cell.cy
                    out[base + 2] = cell.cz
                    cell.writeOverlayDirection(out, base + 3)
                    when (cell.status(minPhotos, minDirs, maxDist)) {
                        CoverageStatus.RED -> {
                            out[base + 6] = 1.00f
                            out[base + 7] = 0.23f
                            out[base + 8] = 0.19f
                            out[base + 9] = STATUS_RED
                        }
                        CoverageStatus.YELLOW -> {
                            out[base + 6] = 1.00f
                            out[base + 7] = 0.80f
                            out[base + 8] = 0.00f
                            out[base + 9] = STATUS_YELLOW
                        }
                        CoverageStatus.GREEN -> {
                            out[base + 6] = 0.19f
                            out[base + 7] = 0.82f
                            out[base + 8] = 0.35f
                            out[base + 9] = STATUS_GREEN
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
     * Projects ALL observed surface voxels from all sides onto the top-down horizontal X-Z plane
     * for the corner radar minimap and full-screen pinch-zoom map.
     * Unscanned areas stay blank. Never affected by live overlay occlusion or mode.
     */
    fun buildTopDownSnapshot(
        settings: ScanSettings,
        pathPoints: List<Pair<Float, Float>>,
        cameraPose: PoseData,
        pins: List<MapPin>,
        reuseCellsFrom: TopDownMapSnapshot? = null,
    ): TopDownMapSnapshot {
        val (fwdX, _, fwdZ) = cameraPose.forwardVector()
        val fwdLen = sqrt(fwdX * fwdX + fwdZ * fwdZ)
        val normFwdX = if (fwdLen > 1e-4f) fwdX / fwdLen else 0f
        val normFwdZ = if (fwdLen > 1e-4f) fwdZ / fwdLen else -1f

        // Cheap path: the caller knows the voxels have not changed (or were rebuilt very
        // recently), so only the camera marker, path and pins are refreshed.
        if (reuseCellsFrom != null) {
            return reuseCellsFrom.copy(
                pathPoints = pathPoints,
                cameraX = cameraPose.tx,
                cameraZ = cameraPose.tz,
                cameraForwardX = normFwdX,
                cameraForwardZ = normFwdZ,
                pins = pins,
            )
        }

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

        return TopDownMapSnapshot(
            cells = cells,
            pathPoints = pathPoints,
            cameraX = cameraPose.tx,
            cameraZ = cameraPose.tz,
            cameraForwardX = normFwdX,
            cameraForwardZ = normFwdZ,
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
        const val FLOATS_PER_INSTANCE = 10

        /** Below this many voxels the map is too sparse to judge depth-vs-map agreement. */
        const val MIN_VOXELS_FOR_DEPTH_AGREEMENT = 60
        const val STATUS_RED = 0.0f
        const val STATUS_YELLOW = 1.0f
        const val STATUS_GREEN = 2.0f

        // cos(100 deg) ≈ -0.17364818; dot < COS_100_DEGREES means angle > 100 degrees
        const val COS_100_DEGREES = -0.17364818f

        // Skip backface culling once photographed from >= 5 distinct directions (>=10° apart)
        const val MANY_DIRECTIONS_SKIP_CULL = 5
        private const val WIDE_SPREAD_RESULTANT_THRESHOLD = 0.45f

        private const val MAX_TRACKED_DIRECTIONS = 12
        private const val COS_10_DEGREES = 0.98480775f // cos(10 deg)
        private const val COORD_BIAS = 1_048_576L
        private const val COORD_MASK = 0x1FFFFFL

        /**
         * Mirrors the exact GPU fragment shader depth occlusion test:
         * Hide if dot is farther than the real surface by more than 30 cm or 10% of distance,
         * whichever is larger. Returns false when live depth is missing (<= 0.05 m).
         */
        fun isOccludedByLiveDepth(dotDepthMeters: Float, realDepthMeters: Float): Boolean {
            if (realDepthMeters <= 0.05f) return false
            val tolerance = max(0.30f, 0.10f * realDepthMeters)
            return (dotDepthMeters - realDepthMeters) > tolerance
        }

        /**
         * Mirrors the exact GPU vertex shader >100° backface culling rule.
         * Returns false when avgDir is (0,0,0) (photographed from many directions).
         */
        fun isCulledByViewAngle(
            avgDirX: Float,
            avgDirY: Float,
            avgDirZ: Float,
            toCamX: Float,
            toCamY: Float,
            toCamZ: Float,
        ): Boolean {
            val dirLenSq = avgDirX * avgDirX + avgDirY * avgDirY + avgDirZ * avgDirZ
            if (dirLenSq < 0.25f) return false // Many directions -> skip rule
            val camLen = sqrt(toCamX * toCamX + toCamY * toCamY + toCamZ * toCamZ)
            if (camLen < 1e-5f) return false
            val dot = (avgDirX * toCamX + avgDirY * toCamY + avgDirZ * toCamZ) / camLen
            return dot < COS_100_DEGREES
        }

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
