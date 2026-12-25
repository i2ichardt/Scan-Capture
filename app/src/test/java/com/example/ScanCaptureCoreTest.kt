package com.example

import com.example.capture.ImageProcessing
import com.example.capture.ScanVerifier
import com.example.data.FileDirHandle
import com.example.data.PoseData
import com.example.data.ScanSettings
import com.example.export.CameraIntrinsicsData
import com.example.export.CapturedFrameRecord
import com.example.export.DepthFrameRecord
import com.example.export.GrayscalePngEncoder
import com.example.export.NerfstudioFormatters
import com.example.mapping.AnchorDriftManager
import com.example.mapping.CoverageStatus
import com.example.mapping.SparseVoxelMap
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.Inflater
import kotlin.math.cos
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ScanCaptureCoreTest {

    @Test
    fun poseMatrixAndAnchorDriftCorrectionAreExact() {
        val halfAngle = Math.toRadians(90.0) / 2.0
        val rotY90 = PoseData(
            tx = 1.5f,
            ty = 0.2f,
            tz = -3.0f,
            qx = 0f,
            qy = sin(halfAngle).toFloat(),
            qz = 0f,
            qw = cos(halfAngle).toFloat(),
        )
        val mat = rotY90.toRowMajorMatrix4x4()
        assertNull("Matrix should be valid orthonormal SE(3)", PoseData.validateTransformMatrix(mat))
        assertEquals(1.5, mat[0][3], 1e-5)
        assertEquals(0.2, mat[1][3], 1e-5)
        assertEquals(-3.0, mat[2][3], 1e-5)

        // Anchor drift correction test:
        // Initial anchor at (1, 0, 0); camera captured at (2, 0, 0) => relative offset (+1, 0, 0).
        // If ARCore later shifts the anchor by (+0.25, 0.1, -0.5) to (1.25, 0.1, -0.5),
        // the final corrected camera pose must move to (2.25, 0.1, -0.5) while keeping originalPose intact.
        val initialAnchor = PoseData(1f, 0f, 0f, 0f, 0f, 0f, 1f)
        val originalCam = PoseData(2f, 0f, 0f, 0f, 0f, 0f, 1f)
        val relPose = initialAnchor.inverse().compose(originalCam)
        val shiftedAnchor = PoseData(1.25f, 0.1f, -0.5f, 0f, 0f, 0f, 1f)

        val intr = CameraIntrinsicsData(1920, 1080, 1450f, 1450f, 960f, 540f)
        val record = CapturedFrameRecord(
            frameNumber = 1,
            filePath = "images/frame_000001.jpg",
            timestampNs = 1000L,
            intrinsics = intr,
            originalPose = originalCam,
            finalPose = originalCam,
            anchorId = 7,
            relativeToAnchorPose = relPose,
            trackingState = "TRACKING",
            sharpness = 120.0,
            exposureTimeNs = 8_000_000L,
            iso = 100,
        )

        val corrected = AnchorDriftManager.applyAnchorCorrections(
            frames = listOf(record),
            finalAnchorPosesById = mapOf(7 to shiftedAnchor),
        ).first()

        // Original pose preserved
        assertEquals(2.0f, corrected.originalPose.tx, 1e-5f)
        // Final pose corrected
        assertEquals(2.25f, corrected.finalPose.tx, 1e-4f)
        assertEquals(0.10f, corrected.finalPose.ty, 1e-4f)
        assertEquals(-0.50f, corrected.finalPose.tz, 1e-4f)
    }

    @Test
    fun png16BitDepthEncoderProducesValidLosslessMillimeters() {
        val w = 4
        val h = 2
        val depths = shortArrayOf(0, 500, 1234, 6000, 1500, 2500, 4096, 6500)
        val png = GrayscalePngEncoder.encode16BitGrayscale(w, h, depths)

        val dis = DataInputStream(ByteArrayInputStream(png))
        // Check PNG 8-byte signature
        assertEquals(0x89, dis.readUnsignedByte())
        assertEquals('P'.code, dis.readUnsignedByte())
        assertEquals('N'.code, dis.readUnsignedByte())
        assertEquals('G'.code, dis.readUnsignedByte())
        dis.skipBytes(4)

        // IHDR chunk
        val ihdrLen = dis.readInt()
        assertEquals(13, ihdrLen)
        val ihdrType = ByteArray(4).also { dis.readFully(it) }.toString(Charsets.US_ASCII)
        assertEquals("IHDR", ihdrType)
        assertEquals(w, dis.readInt())
        assertEquals(h, dis.readInt())
        assertEquals(16, dis.readUnsignedByte()) // 16-bit depth!
        assertEquals(0, dis.readUnsignedByte())  // Grayscale color type 0!
        dis.skipBytes(3 + 4) // compression/filter/interlace + CRC

        // IDAT chunk
        val idatLen = dis.readInt()
        val idatType = ByteArray(4).also { dis.readFully(it) }.toString(Charsets.US_ASCII)
        assertEquals("IDAT", idatType)
        val compressed = ByteArray(idatLen).also { dis.readFully(it) }

        val inflater = Inflater()
        inflater.setInput(compressed)
        val expectedRawLen = h * (1 + w * 2)
        val raw = ByteArray(expectedRawLen)
        val decodedLen = inflater.inflate(raw)
        inflater.end()
        assertEquals(expectedRawLen, decodedLen)

        // Verify big-endian uint16 pixel values match input depths exactly
        val row0Pixel2Hi = raw[1 + 2 * 2].toInt() and 0xFF
        val row0Pixel2Lo = raw[1 + 2 * 2 + 1].toInt() and 0xFF
        assertEquals(1234, (row0Pixel2Hi shl 8) or row0Pixel2Lo)

        val row1Pixel3Offset = (1 + w * 2) + 1 + 3 * 2
        val hi = raw[row1Pixel3Offset].toInt() and 0xFF
        val lo = raw[row1Pixel3Offset + 1].toInt() and 0xFF
        assertEquals(6500, (hi shl 8) or lo)
    }

    @Test
    fun sparseVoxelMapTransitionsRedYellowGreenByDirectionsAndDistance() {
        val map = SparseVoxelMap(voxelSizeMeters = 0.10f)
        val settings = ScanSettings(
            greenMinPhotos = 5,
            greenMinDirections = 3,
            greenMaxDistanceMeters = 4.0f,
        )

        // Target surface voxel around (0.05, 0.05, 0.05)
        val wx = 0.05f
        val wy = 0.05f
        val wz = 0.05f

        // 1. Live preview only (no saved photo): RED
        map.observeWorldPoint(wx, wy, wz, PoseData(0f, 0f, 3f, 0f, 0f, 0f, 1f), savedPhotoNumber = null)
        assertEquals(CoverageStatus.RED, map.getStatusAt(wx, wy, wz, settings))

        // 2. One saved photo: still RED
        map.observeWorldPoint(wx, wy, wz, PoseData(0f, 0f, 3f, 0f, 0f, 0f, 1f), savedPhotoNumber = 1)
        assertEquals(CoverageStatus.RED, map.getStatusAt(wx, wy, wz, settings))

        // 3. Second saved photo from same direction: YELLOW
        map.observeWorldPoint(wx, wy, wz, PoseData(0f, 0f, 3.1f, 0f, 0f, 0f, 1f), savedPhotoNumber = 2)
        assertEquals(CoverageStatus.YELLOW, map.getStatusAt(wx, wy, wz, settings))

        // 4. Five saved photos all from the SAME viewing direction (< 10 deg apart): still YELLOW!
        map.observeWorldPoint(wx, wy, wz, PoseData(0f, 0f, 3.2f, 0f, 0f, 0f, 1f), savedPhotoNumber = 3)
        map.observeWorldPoint(wx, wy, wz, PoseData(0f, 0f, 3.3f, 0f, 0f, 0f, 1f), savedPhotoNumber = 4)
        map.observeWorldPoint(wx, wy, wz, PoseData(0f, 0f, 3.4f, 0f, 0f, 0f, 1f), savedPhotoNumber = 5)
        assertEquals(CoverageStatus.YELLOW, map.getStatusAt(wx, wy, wz, settings))

        // 5. Add two more saved photos from clearly distinct viewing directions (> 10 deg apart), within 4m: GREEN!
        map.observeWorldPoint(wx, wy, wz, PoseData(2.0f, 0f, 2.0f, 0f, 0f, 0f, 1f), savedPhotoNumber = 6)
        map.observeWorldPoint(wx, wy, wz, PoseData(-2.0f, 0f, 2.0f, 0f, 0f, 0f, 1f), savedPhotoNumber = 7)
        assertEquals(CoverageStatus.GREEN, map.getStatusAt(wx, wy, wz, settings))
    }

    @Test
    fun sharpnessCheckDistinguishesSharpFromBlurry() {
        val w = 64
        val h = 64
        val flat = ByteArray(w * h) { 120.toByte() }
        val sharp = ByteArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            if ((x + y) % 2 == 0) 220.toByte() else 30.toByte()
        }
        val flatMetrics = ImageProcessing.computeSharpnessAndLumaFromArray(flat, w, h)
        val sharpMetrics = ImageProcessing.computeSharpnessAndLumaFromArray(sharp, w, h)

        assertTrue("Flat image should have ~0 Laplacian variance", flatMetrics.laplacianVariance < 1.0)
        assertTrue("Sharp checkerboard should have high Laplacian variance", sharpMetrics.laplacianVariance > 1000.0)
    }

    @Test
    fun scanVerifierPassesValidNerfstudioScanAndCatchesMissingFiles() = runTest {
        val tempRoot = Files.createTempDirectory("scancapture_test").toFile()
        try {
            val scanDir = File(tempRoot, "scan_20261225_060000").apply { mkdirs() }
            val segDir = File(scanDir, "segment_001").apply { mkdirs() }
            val imagesDir = File(segDir, "images").apply { mkdirs() }
            val depthDir = File(segDir, "depth").apply { mkdirs() }
            val confDir = File(segDir, "confidence").apply { mkdirs() }

            val intr = CameraIntrinsicsData(1920, 1080, 1450f, 1450f, 960f, 540f)
            val frames = listOf(
                CapturedFrameRecord(
                    frameNumber = 1,
                    filePath = "images/frame_000001.jpg",
                    timestampNs = 100L,
                    intrinsics = intr,
                    originalPose = PoseData.IDENTITY,
                    finalPose = PoseData(0.1f, 0f, 0f, 0f, 0f, 0f, 1f),
                    anchorId = 1,
                    relativeToAnchorPose = PoseData.IDENTITY,
                    trackingState = "TRACKING",
                    sharpness = 140.0,
                    exposureTimeNs = 4_000_000L,
                    iso = 80,
                ),
                CapturedFrameRecord(
                    frameNumber = 2,
                    filePath = "images/frame_000002.jpg",
                    timestampNs = 200L,
                    intrinsics = intr,
                    originalPose = PoseData(0.25f, 0f, 0f, 0f, 0f, 0f, 1f),
                    finalPose = PoseData(0.35f, 0f, 0f, 0f, 0f, 0f, 1f),
                    anchorId = 1,
                    relativeToAnchorPose = PoseData(0.25f, 0f, 0f, 0f, 0f, 0f, 1f),
                    trackingState = "TRACKING",
                    sharpness = 160.0,
                    exposureTimeNs = 4_000_000L,
                    iso = 80,
                ),
            )

            // Write minimal valid JPEG header bytes
            val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
            File(imagesDir, "frame_000001.jpg").writeBytes(fakeJpeg)
            File(imagesDir, "frame_000002.jpg").writeBytes(fakeJpeg)

            // Write valid 16-bit depth & 8-bit confidence PNG for frame 1
            File(depthDir, "frame_000001.png").writeBytes(
                GrayscalePngEncoder.encode16BitGrayscale(2, 2, shortArrayOf(1000, 1100, 1200, 1300))
            )
            File(confDir, "frame_000001.png").writeBytes(
                GrayscalePngEncoder.encode8BitGrayscale(2, 2, byteArrayOf(200.toByte(), 200.toByte(), 200.toByte(), 200.toByte()))
            )
            val depthRecs = listOf(
                DepthFrameRecord(
                    frameNumber = 1,
                    depthFilePath = "depth/frame_000001.png",
                    confidenceFilePath = "confidence/frame_000001.png",
                    depthTimestampNs = 100L,
                    depthWidth = 2,
                    depthHeight = 2,
                    depthIntrinsics = intr.scaledTo(2, 2),
                    cameraPose = PoseData.IDENTITY,
                )
            )

            val segHandle = FileDirHandle(segDir)
            segHandle.writeText("transforms.json", "application/json", NerfstudioFormatters.buildTransformsJson(frames, intr))
            segHandle.writeText("frames.csv", "text/csv", NerfstudioFormatters.buildFramesCsv(frames))
            segHandle.writeText("depth_info.csv", "text/csv", NerfstudioFormatters.buildDepthInfoCsv(depthRecs))
            segHandle.writeText("points.ply", "application/octet-stream", NerfstudioFormatters.buildPointsPly(emptyList()))
            segHandle.writeText(
                "metadata.json",
                "application/json",
                NerfstudioFormatters.buildMetadataJson(
                    phoneModel = "Google Pixel 8 Pro",
                    androidVersion = "15",
                    androidSdkInt = 35,
                    appVersionName = "1.0",
                    appVersionCode = 1,
                    imageWidth = 1920,
                    imageHeight = 1080,
                    depthMode = "AUTOMATIC_RAW_DEPTH",
                    segmentIndex = 1,
                    createdIsoUtc = "2026-12-25T06:00:00Z",
                    settings = ScanSettings(),
                    photoCount = 2,
                    depthCount = 1,
                    anchorCorrected = true,
                )
            )

            // 1. Valid scan must PASS
            val passResult = ScanVerifier.verifyScan(FileDirHandle(scanDir))
            assertTrue("Expected valid scan to PASS, got: ${passResult.summary} ${passResult.segmentReports}", passResult.passed)
            assertEquals(2, passResult.totalPhotosVerified)

            // 2. Delete one JPEG => must FAIL clearly
            File(imagesDir, "frame_000002.jpg").delete()
            val failResult = ScanVerifier.verifyScan(FileDirHandle(scanDir))
            assertFalse("Expected missing JPEG to FAIL verification", failResult.passed)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun liveDepthOcclusionUsesMaxOf30CmOr10Percent() {
        // At 2.0 m real surface: tolerance = max(0.30, 0.20) = 0.30 m
        assertFalse(SparseVoxelMap.isOccludedByLiveDepth(dotDepthMeters = 2.25f, realDepthMeters = 2.0f))
        assertTrue(SparseVoxelMap.isOccludedByLiveDepth(dotDepthMeters = 2.35f, realDepthMeters = 2.0f))

        // At 5.0 m real surface: tolerance = max(0.30, 0.50) = 0.50 m
        assertFalse(SparseVoxelMap.isOccludedByLiveDepth(dotDepthMeters = 5.45f, realDepthMeters = 5.0f))
        assertTrue(SparseVoxelMap.isOccludedByLiveDepth(dotDepthMeters = 5.55f, realDepthMeters = 5.0f))

        // Missing live depth (0 mm) must not cull by live depth
        assertFalse(SparseVoxelMap.isOccludedByLiveDepth(dotDepthMeters = 4.0f, realDepthMeters = 0.0f))
    }

    @Test
    fun backfaceCullingHidesOppositeWallSideButKeepsTopDownMapAndManyDirectionVoxels() {
        val map = SparseVoxelMap(voxelSizeMeters = 0.10f)
        val settings = ScanSettings()

        // 1. Scan a front wall at (0.05, 1.05, 0.05) from the +Z side (z = +3.0 m)
        val wx = 0.05f
        val wy = 1.05f
        val wz = 0.05f
        map.observeWorldPoint(wx, wy, wz, PoseData(0f, 1f, 3f, 0f, 0f, 0f, 1f), savedPhotoNumber = 1)
        map.observeWorldPoint(wx, wy, wz, PoseData(0.3f, 1f, 3f, 0f, 0f, 0f, 1f), savedPhotoNumber = 2)

        val dir = map.getOverlayDirectionAt(wx, wy, wz)!!
        // Viewing from the same (+Z) side: NOT culled
        assertFalse(
            SparseVoxelMap.isCulledByViewAngle(dir[0], dir[1], dir[2], 0f, 0f, 3f)
        )
        // Viewing from the opposite (-Z) side (180° > 100°): CULLED
        assertTrue(
            SparseVoxelMap.isCulledByViewAngle(dir[0], dir[1], dir[2], 0f, 0f, -3f)
        )
        // Viewing from 115° away: CULLED
        val rad115 = Math.toRadians(115.0)
        assertTrue(
            SparseVoxelMap.isCulledByViewAngle(
                dir[0], dir[1], dir[2],
                sin(rad115).toFloat(), 0f, cos(rad115).toFloat(),
            )
        )

        // Hidden dots MUST still remain in the map, top-down map, and PLY export!
        val topDown = map.buildTopDownSnapshot(
            settings = settings,
            pathPoints = emptyList(),
            cameraPose = PoseData(0f, 1f, -3f, 0f, 0f, 0f, 1f),
            pins = emptyList(),
        )
        assertEquals(1, topDown.cells.size)
        assertEquals(1, map.exportPlyVertices().size)

        // 2. Voxel photographed from many directions (5+ distinct directions >= 10° apart) skips rule
        val px = 2.05f
        val py = 1.05f
        val pz = 0.05f
        for (i in 0 until 6) {
            val angle = Math.toRadians(i * 60.0)
            val camPose = PoseData(
                tx = px + (2.0 * cos(angle)).toFloat(),
                ty = py,
                tz = pz + (2.0 * sin(angle)).toFloat(),
                qx = 0f, qy = 0f, qz = 0f, qw = 1f,
            )
            map.observeWorldPoint(px, py, pz, camPose, savedPhotoNumber = 10 + i)
        }
        val multiDir = map.getOverlayDirectionAt(px, py, pz)!!
        assertEquals(0f, multiDir[0], 1e-5f)
        assertEquals(0f, multiDir[1], 1e-5f)
        assertEquals(0f, multiDir[2], 1e-5f)
        assertFalse(
            SparseVoxelMap.isCulledByViewAngle(multiDir[0], multiDir[1], multiDir[2], 0f, 0f, -3f)
        )
    }

    @Test
    fun overlayModeCyclesThroughAllThreeStates() {
        assertEquals(com.example.ar.OverlayMode.NEEDS_WORK, com.example.ar.OverlayMode.VISIBLE_ONLY.next())
        assertEquals(com.example.ar.OverlayMode.OFF, com.example.ar.OverlayMode.NEEDS_WORK.next())
        assertEquals(com.example.ar.OverlayMode.VISIBLE_ONLY, com.example.ar.OverlayMode.OFF.next())
    }
}

