package com.example

import com.example.capture.ImageProcessing
import com.example.capture.ScanVerifier
import com.example.data.FileDirHandle
import com.example.data.PoseData
import com.example.data.PoseHistoryBuffer
import com.example.data.ScanSettings
import com.example.data.SegmentDirs
import com.example.export.CameraIntrinsicsData
import com.example.export.CapturedFrameRecord
import com.example.export.DepthFrameRecord
import com.example.export.GrayscalePngEncoder
import com.example.export.NerfstudioFormatters
import com.example.export.PointCloudRebuilder
import com.example.mapping.AnchorDriftManager
import com.example.mapping.CoverageStatus
import com.example.mapping.DepthAgreementResult
import com.example.mapping.SparseVoxelMap
import com.example.mapping.TrackingJumpDetector
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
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
                    originalDepthPose = PoseData.IDENTITY,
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

    @Test
    fun trackingJumpDetectorFlags120CmJumpRecoversOnMatchingDepthAndSplitsOnTimeout() {
        val detector = TrackingJumpDetector()
        val p0 = PoseData(0f, 0f, 0f, 0f, 0f, 0f, 1f)
        val p1 = PoseData(0.05f, 0f, 0f, 0f, 0f, 0f, 1f) // 5 cm in 50 ms = 1.0 m/s normal walk
        val pJump = PoseData(1.25f, 0f, 0f, 0f, 0f, 0f, 1f) // 1.2 m sudden jump in 50 ms!

        val e0 = detector.evaluate(p0, 1_000_000_000L, nowMs = 1000L, depthAgreement = null, depthAvailable = true)
        assertFalse(e0.isJumpActive)

        val e1 = detector.evaluate(p1, 1_050_000_000L, nowMs = 1050L, depthAgreement = null, depthAvailable = true)
        assertFalse(e1.isJumpActive)

        val eJump = detector.evaluate(pJump, 1_100_000_000L, nowMs = 1100L, depthAgreement = null, depthAvailable = true)
        assertTrue("1.2m jump must be flagged", eJump.isJumpActive)
        assertTrue(eJump.newlyTriggered)
        assertFalse(eJump.shouldStartNewSegment)

        // Matching depth agreement over 3 consecutive frames recovers cleanly
        val goodDepth = DepthAgreementResult(overlappingRays = 30, disagreeingRays = 2, medianAbsErrorMeters = 0.06f)
        val r1 = detector.evaluate(p1, 1_200_000_000L, nowMs = 1200L, depthAgreement = goodDepth, depthAvailable = true)
        assertTrue(r1.isJumpActive)
        val r2 = detector.evaluate(p1, 1_300_000_000L, nowMs = 1300L, depthAgreement = goodDepth, depthAvailable = true)
        assertTrue(r2.isJumpActive)
        val r3 = detector.evaluate(p1, 1_400_000_000L, nowMs = 1400L, depthAgreement = goodDepth, depthAvailable = true)
        assertFalse("Should recover after matching map", r3.isJumpActive)
        assertTrue(r3.recovered)

        // Depth-vs-map >25cm disagreement over most of view triggers jump, and 8s timeout splits segment
        val badDepth = DepthAgreementResult(overlappingRays = 40, disagreeingRays = 34, medianAbsErrorMeters = 0.60f)
        val d1 = detector.evaluate(p1, 1_500_000_000L, nowMs = 2000L, depthAgreement = badDepth, depthAvailable = true)
        assertTrue("Strong >25cm depth mismatch must flag jump immediately", d1.isJumpActive)
        val dTimeout = detector.evaluate(p1, 10_600_000_000L, nowMs = 10_500L, depthAgreement = badDepth, depthAvailable = true)
        assertTrue("Unrecoverable jump >8s must request new segment", dTimeout.shouldStartNewSegment)
    }

    @Test
    fun anchorDriftManagerDoesNotInventCorrectionsAndAppliesExactDeltaToDepthPoses() {
        val intr = CameraIntrinsicsData(1920, 1080, 1450f, 1450f, 960f, 540f)
        val anchor0 = PoseData(1f, 0f, 0f, 0f, 0f, 0f, 1f)
        val camPose = PoseData(2.0f, 0.5f, -1.0f, 0f, 0f, 0f, 1f)
        val rel = anchor0.inverse().compose(camPose)

        val frame = CapturedFrameRecord(
            frameNumber = 1,
            filePath = "images/frame_000001.jpg",
            timestampNs = 2_000_000_000L,
            intrinsics = intr,
            originalPose = camPose,
            finalPose = camPose,
            anchorId = 3,
            relativeToAnchorPose = rel,
            trackingState = "TRACKING",
            sharpness = 120.0,
            exposureTimeNs = 4_000_000L,
            iso = 100,
        )

        // 1. If anchor did NOT move, finalPose must remain strictly identical to originalPose
        val unchanged = AnchorDriftManager.applyAnchorCorrections(
            frames = listOf(frame),
            finalAnchorPosesById = mapOf(3 to anchor0),
        ).first()
        assertEquals(camPose.tx, unchanged.finalPose.tx, 0f)
        assertEquals(camPose.ty, unchanged.finalPose.ty, 0f)
        assertEquals(camPose.tz, unchanged.finalPose.tz, 0f)

        // 2. If anchor moved by (+0.30, -0.10, +0.20), matching depth pose interpolated 80 ms earlier
        //    must receive the exact same rigid correction in finalDepthPose while preserving originalDepthPose!
        val movedAnchor = PoseData(1.30f, -0.10f, 0.20f, 0f, 0f, 0f, 1f)
        val correctedFrames = AnchorDriftManager.applyAnchorCorrections(
            frames = listOf(frame),
            finalAnchorPosesById = mapOf(3 to movedAnchor),
        )
        val origDepthPose = PoseData(1.92f, 0.5f, -1.0f, 0f, 0f, 0f, 1f)
        val depthRec = DepthFrameRecord(
            frameNumber = 1,
            depthFilePath = "depth/frame_000001.png",
            confidenceFilePath = "confidence/frame_000001.png",
            depthTimestampNs = 1_920_000_000L,
            depthWidth = 160,
            depthHeight = 120,
            depthIntrinsics = intr.scaledTo(160, 120),
            originalDepthPose = origDepthPose,
            finalDepthPose = origDepthPose,
        )
        val correctedDepth = AnchorDriftManager.applyCorrectionToDepthRecords(
            depthRecords = listOf(depthRec),
            correctedFrames = correctedFrames,
        ).first()

        assertEquals(1.92f, correctedDepth.originalDepthPose.tx, 1e-5f)
        assertEquals(2.22f, correctedDepth.finalDepthPose.tx, 1e-4f)
        assertEquals(0.40f, correctedDepth.finalDepthPose.ty, 1e-4f)
        assertEquals(-0.80f, correctedDepth.finalDepthPose.tz, 1e-4f)
    }

    @Test
    fun poseHistoryInterpolatesDepthPose80MsEarlier() {
        val history = PoseHistoryBuffer(maxEntries = 30)
        // Camera moves smoothly along +X at 1.0 m/s from t=1.0s to t=1.2s
        history.record(1_000_000_000L, PoseData(0.0f, 0f, 0f, 0f, 0f, 0f, 1f))
        history.record(1_100_000_000L, PoseData(0.1f, 0f, 0f, 0f, 0f, 0f, 1f))
        history.record(1_200_000_000L, PoseData(0.2f, 0f, 0f, 0f, 0f, 0f, 1f))

        // Depth timestamp is 80 ms earlier than 1.20 s -> 1.12 s => x should be 0.12 m
        val interp = history.interpolateAt(
            targetTimestampNs = 1_120_000_000L,
            fallbackPose = PoseData(0.2f, 0f, 0f, 0f, 0f, 0f, 1f),
        )
        assertEquals(0.12f, interp.tx, 1e-4f)
    }

    @Test
    fun png16And8BitDecodersRoundTripExactly() {
        val w = 8
        val h = 4
        val depthIn = ShortArray(w * h) { idx -> ((idx + 1) * 200).toShort() }
        val confIn = ByteArray(w * h) { idx -> ((idx * 7) and 0xFF).toByte() }

        val png16 = GrayscalePngEncoder.encode16BitGrayscale(w, h, depthIn)
        val png8 = GrayscalePngEncoder.encode8BitGrayscale(w, h, confIn)

        val decoded16 = GrayscalePngEncoder.decode16BitGrayscale(png16)!!
        val decoded8 = GrayscalePngEncoder.decode8BitGrayscale(png8)!!

        assertEquals(w, decoded16.width)
        assertEquals(h, decoded16.height)
        for (i in depthIn.indices) {
            assertEquals(depthIn[i], decoded16.depthMm[i])
        }
        assertEquals(w, decoded8.width)
        assertEquals(h, decoded8.height)
        for (i in confIn.indices) {
            assertEquals(confIn[i], decoded8.values[i])
        }
    }

    @Test
    fun pointCloudRebuilderMergesConfidentDepthWithin5mInto25MmGrid() {
        val tempRoot = Files.createTempDirectory("scancapture_pc_test").toFile()
        try {
            val segDir = File(tempRoot, "segment_001").apply { mkdirs() }
            val imagesDir = File(segDir, "images").apply { mkdirs() }
            val depthDir = File(segDir, "depth").apply { mkdirs() }
            val confDir = File(segDir, "confidence").apply { mkdirs() }

            val segDirs = SegmentDirs(
                segmentIndex = 1,
                segmentName = "segment_001",
                segmentDir = FileDirHandle(segDir),
                imagesDir = FileDirHandle(imagesDir),
                depthDir = FileDirHandle(depthDir),
                confidenceDir = FileDirHandle(confDir),
            )

            // 4x1 depth image:
            // pixel 0: 2010 mm, conf 220 -> INCLUDED (voxel z = -81)
            // pixel 1: 2015 mm, conf 220 -> merges into same 2.5 cm voxel (-81)
            // pixel 2: 5500 mm (>5m!), conf 240 -> EXCLUDED (>5m)
            // pixel 3: 2010 mm, conf 50 (<128!) -> EXCLUDED (low confidence)
            val depthMm = shortArrayOf(2010, 2015, 5500, 2010)
            val conf = byteArrayOf(220.toByte(), 220.toByte(), 240.toByte(), 50.toByte())
            File(depthDir, "frame_000001.png").writeBytes(GrayscalePngEncoder.encode16BitGrayscale(4, 1, depthMm))
            File(confDir, "frame_000001.png").writeBytes(GrayscalePngEncoder.encode8BitGrayscale(4, 1, conf))

            // High focal length so pixels 0 and 1 land within the same 2.5 cm voxel!
            val intr = CameraIntrinsicsData(4, 1, 1000f, 1000f, 2f, 0.5f)
            val rec = DepthFrameRecord(
                frameNumber = 1,
                depthFilePath = "depth/frame_000001.png",
                confidenceFilePath = "confidence/frame_000001.png",
                depthTimestampNs = 1_000_000_000L,
                depthWidth = 4,
                depthHeight = 1,
                depthIntrinsics = intr,
                originalDepthPose = PoseData.IDENTITY,
                finalDepthPose = PoseData(1.0f, 0f, 0f, 0f, 0f, 0f, 1f), // corrected pose shifted +1m X
            )

            var progressCalls = 0
            val result = PointCloudRebuilder.rebuildAndWritePly(
                segmentDirs = segDirs,
                depthRecords = listOf(rec),
                minConfidence = 128,
                fallbackVertices = emptyList(),
                onProgress = { _, _ -> progressCalls++ },
            )

            assertTrue(progressCalls > 0)
            assertEquals(0.025, result.voxelSizeMeters, 1e-6)
            assertEquals("Pixels 0 & 1 should merge into 1 voxel at 2.5cm, pixels 2 & 3 filtered", 1, result.pointCount)
            val plyText = File(segDir, "points.ply").readText()
            assertTrue(plyText.contains("element vertex 1"))
            // Final pose shifted X by +1.0 m so vertex X should be near +1.0 m
            val vertexLine = plyText.lines().last { it.isNotBlank() }
            val vx = vertexLine.split(" ")[0].toFloat()
            assertEquals(1.0f, vx, 0.05f)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun transformsJsonIncludesPlyFilePathAndZeroDistortionAndVerifierReportsAllMetrics() = runTest {
        val tempRoot = Files.createTempDirectory("scancapture_verify_metrics").toFile()
        try {
            val scanDir = File(tempRoot, "scan_20261225_070000").apply { mkdirs() }
            val segDir = File(scanDir, "segment_001").apply { mkdirs() }
            val imagesDir = File(segDir, "images").apply { mkdirs() }
            val depthDir = File(segDir, "depth").apply { mkdirs() }
            val confDir = File(segDir, "confidence").apply { mkdirs() }

            val intr = CameraIntrinsicsData(1920, 1080, 1450f, 1450f, 960f, 540f)
            val frames = listOf(
                CapturedFrameRecord(
                    frameNumber = 1,
                    filePath = "images/frame_000001.jpg",
                    timestampNs = 1_000_000_000L,
                    intrinsics = intr,
                    originalPose = PoseData.IDENTITY,
                    finalPose = PoseData.IDENTITY,
                    anchorId = 1,
                    relativeToAnchorPose = PoseData.IDENTITY,
                    trackingState = "TRACKING",
                    sharpness = 140.0,
                    exposureTimeNs = 4_000_000L, // 4 ms
                    iso = 100,
                    hasDepth = true,
                    poseJump = false,
                ),
                CapturedFrameRecord(
                    frameNumber = 2,
                    filePath = "images/frame_000002.jpg",
                    timestampNs = 4_500_000_000L, // 3.5 s gap
                    intrinsics = intr,
                    originalPose = PoseData(0.25f, 0f, 0f, 0f, 0f, 0f, 1f),
                    finalPose = PoseData(0.25f, 0f, 0f, 0f, 0f, 0f, 1f),
                    anchorId = 1,
                    relativeToAnchorPose = PoseData(0.25f, 0f, 0f, 0f, 0f, 0f, 1f),
                    trackingState = "TRACKING",
                    sharpness = 160.0,
                    exposureTimeNs = 8_000_000L, // 8 ms -> +1 stop
                    iso = 200, // +1 stop -> total 2.0 EV range
                    hasDepth = false,
                    poseJump = true,
                ),
            )

            val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
            File(imagesDir, "frame_000001.jpg").writeBytes(fakeJpeg)
            File(imagesDir, "frame_000002.jpg").writeBytes(fakeJpeg)
            File(depthDir, "frame_000001.png").writeBytes(
                GrayscalePngEncoder.encode16BitGrayscale(2, 2, shortArrayOf(1000, 1100, 1200, 1300))
            )
            File(confDir, "frame_000001.png").writeBytes(
                GrayscalePngEncoder.encode8BitGrayscale(2, 2, byteArrayOf(200.toByte(), 200.toByte(), 200.toByte(), 200.toByte()))
            )

            val transformsText = NerfstudioFormatters.buildTransformsJson(frames, intr)
            val tJson = JSONObject(transformsText)
            assertEquals("points.ply", tJson.getString("ply_file_path"))
            assertEquals(0.0, tJson.getDouble("k1"), 0.0)
            assertEquals(0.0, tJson.getDouble("k2"), 0.0)
            assertEquals(0.0, tJson.getDouble("p1"), 0.0)
            assertEquals(0.0, tJson.getDouble("p2"), 0.0)

            val segHandle = FileDirHandle(segDir)
            segHandle.writeText("transforms.json", "application/json", transformsText)
            segHandle.writeText("frames.csv", "text/csv", NerfstudioFormatters.buildFramesCsv(frames))
            segHandle.writeText(
                "points.ply",
                "application/octet-stream",
                NerfstudioFormatters.buildPointsPly(
                    listOf(
                        com.example.export.PlyVertex(0f, 0f, -1f, 255, 0, 0),
                        com.example.export.PlyVertex(0.05f, 0f, -1f, 0, 255, 0),
                    )
                ),
            )
            segHandle.writeText(
                "metadata.json",
                "application/json",
                NerfstudioFormatters.buildMetadataJson(
                    phoneModel = "Google Pixel 8 Pro",
                    androidVersion = "15",
                    androidSdkInt = 35,
                    appVersionName = "2.0",
                    appVersionCode = 2,
                    imageWidth = 1920,
                    imageHeight = 1080,
                    depthMode = "AUTOMATIC_RAW_DEPTH",
                    segmentIndex = 1,
                    createdIsoUtc = "2026-12-25T07:00:00Z",
                    settings = ScanSettings(),
                    photoCount = 2,
                    depthCount = 1,
                    anchorCorrected = true,
                    pointCloudCount = 2,
                    pointCloudVoxelMeters = 0.025,
                ),
            )

            val res = ScanVerifier.verifyScan(FileDirHandle(scanDir))
            assertTrue(res.passed)
            assertEquals(2, res.totalPhotosVerified)
            assertEquals(1, res.totalDepthVerified)
            assertEquals(1, res.totalPoseJumps)
            assertEquals(3.5, res.longestGapSeconds, 0.05)
            assertEquals(2, res.totalPoints)
            assertTrue(res.allPlyPathsValid)
            assertTrue("Exposure range should report ~2.00 stops, got: ${res.exposureSummary}", res.exposureSummary.contains("2.00 stops"))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun gpsCsvFormatsFullAndOptionalFieldsCorrectly() {
        val full = com.example.export.GpsRecord(
            elapsedRealtimeNs = 123_456_789_000L,
            utcTime = "2026-12-25T18:30:01.250Z",
            latitude = 37.42199833,
            longitude = -122.08400000,
            altitudeMeters = 12.345,
            horizontalAccuracyMeters = 3.25f,
            verticalAccuracyMeters = 4.50f,
            speedMps = 1.15f,
            bearingDeg = 182.5f,
        )
        val sparse = com.example.export.GpsRecord(
            elapsedRealtimeNs = 124_456_789_000L,
            utcTime = "2026-12-25T18:30:02.250Z",
            latitude = 37.42200000,
            longitude = -122.08401000,
            altitudeMeters = null,
            horizontalAccuracyMeters = 6.0f,
            verticalAccuracyMeters = null,
            speedMps = null,
            bearingDeg = null,
        )
        val csv = NerfstudioFormatters.buildGpsCsv(listOf(full, sparse))
        val lines = csv.lines().filter { it.isNotBlank() }
        assertEquals(3, lines.size)
        assertEquals(
            "elapsed_realtime_ns,utc_time,latitude,longitude,altitude_m,horizontal_accuracy_m,vertical_accuracy_m,speed_mps,bearing_deg",
            lines[0],
        )
        assertEquals(
            "123456789000,2026-12-25T18:30:01.250Z,37.42199833,-122.08400000,12.345,3.250,4.500,1.150,182.50",
            lines[1],
        )
        assertEquals(
            "124456789000,2026-12-25T18:30:02.250Z,37.42200000,-122.08401000,,6.000,,,",
            lines[2],
        )
    }

    @Test
    fun headingCsvAndMetadataDocumentMagneticNorthAndDualClocks() {
        // 3-element rotation vector derives qw = sqrt(1 - x^2 - y^2 - z^2)
        val h3 = com.example.capture.LocationHeadingLogger.extractHeadingRecord(
            eventTimestampNs = 10_000_000L,
            values = floatArrayOf(0f, 0f, 0.6f),
        )
        assertEquals(0.8f, h3.qw, 1e-5f)
        assertNull(h3.headingAccuracyRad)

        // 5-element rotation vector preserves qw and heading accuracy
        val h5 = com.example.capture.LocationHeadingLogger.extractHeadingRecord(
            eventTimestampNs = 110_000_000L,
            values = floatArrayOf(0f, 0f, 0.5f, 0.866025f, 0.12f),
        )
        assertEquals(0.866025f, h5.qw, 1e-5f)
        assertEquals(0.12f, h5.headingAccuracyRad ?: -1f, 1e-5f)

        val hCsv = NerfstudioFormatters.buildHeadingCsv(listOf(h3, h5))
        val hLines = hCsv.lines().filter { it.isNotBlank() }
        assertEquals("event_timestamp_ns,qx,qy,qz,qw,heading_accuracy_rad", hLines[0])
        assertEquals(3, hLines.size)
        assertTrue(hLines[2].endsWith("0.12000"))

        val startClocks = com.example.export.ClockPair(
            arcoreTimestampNs = 5_000_000_000L,
            elapsedRealtimeNs = 900_000_000_000L,
            utcTime = "2026-12-25T18:30:00.000Z",
        )
        val endClocks = com.example.export.ClockPair(
            arcoreTimestampNs = 65_000_000_000L,
            elapsedRealtimeNs = 960_000_000_000L,
            utcTime = "2026-12-25T18:31:00.000Z",
        )
        val metaText = NerfstudioFormatters.buildMetadataJson(
            phoneModel = "Google Pixel 8 Pro",
            androidVersion = "15",
            androidSdkInt = 35,
            appVersionName = "2.0",
            appVersionCode = 2,
            imageWidth = 1920,
            imageHeight = 1080,
            depthMode = "AUTOMATIC_RAW_DEPTH",
            segmentIndex = 1,
            createdIsoUtc = "2026-12-25T18:30:00Z",
            settings = ScanSettings(),
            photoCount = 10,
            depthCount = 8,
            anchorCorrected = true,
            gpsPointCount = 60,
            headingSampleCount = 600,
            gpsPermissionGranted = true,
            segmentStartClocks = startClocks,
            segmentEndClocks = endClocks,
        )
        val meta = JSONObject(metaText)
        assertEquals("magnetic_north", meta.getString("heading_reference"))
        assertTrue(meta.getString("heading_note").contains("magnetic north"))
        assertEquals(60, meta.getInt("gps_point_count"))
        assertEquals(600, meta.getInt("heading_sample_count"))
        assertEquals(5_000_000_000L, meta.getJSONObject("segment_start_clocks").getLong("arcore_timestamp_ns"))
        assertEquals(900_000_000_000L, meta.getJSONObject("segment_start_clocks").getLong("elapsed_realtime_ns"))
        assertEquals(65_000_000_000L, meta.getJSONObject("segment_end_clocks").getLong("arcore_timestamp_ns"))
        assertEquals(960_000_000_000L, meta.getJSONObject("segment_end_clocks").getLong("elapsed_realtime_ns"))
    }

    @Test
    fun framesCsvIncludesElapsedRealtimeNsAndVerifierReportsGpsMetrics() = runTest {
        val tempRoot = Files.createTempDirectory("scancapture_gps_verify").toFile()
        try {
            val scanDir = File(tempRoot, "scan_20261225_100000").apply { mkdirs() }
            val segDir = File(scanDir, "segment_001").apply { mkdirs() }
            val imagesDir = File(segDir, "images").apply { mkdirs() }

            val intr = CameraIntrinsicsData(1920, 1080, 1450f, 1450f, 960f, 540f)
            val frames = listOf(
                CapturedFrameRecord(
                    frameNumber = 1,
                    filePath = "images/frame_000001.jpg",
                    timestampNs = 1_000_000_000L,
                    intrinsics = intr,
                    originalPose = PoseData(1.2f, 0.3f, -0.4f, 0f, 0f, 0f, 1f),
                    finalPose = PoseData(1.2f, 0.3f, -0.4f, 0f, 0f, 0f, 1f),
                    anchorId = 1,
                    relativeToAnchorPose = PoseData.IDENTITY,
                    trackingState = "TRACKING",
                    sharpness = 140.0,
                    exposureTimeNs = 4_000_000L,
                    iso = 100,
                    elapsedRealtimeNs = 900_123_456_789L,
                )
            )
            val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
            File(imagesDir, "frame_000001.jpg").writeBytes(fakeJpeg)

            val framesCsv = NerfstudioFormatters.buildFramesCsv(frames)
            val header = framesCsv.lines().first().split(',')
            val elapsedIdx = header.indexOf("elapsed_realtime_ns")
            assertTrue("frames.csv must contain elapsed_realtime_ns header", elapsedIdx >= 0)
            assertEquals("900123456789", framesCsv.lines()[1].split(',')[elapsedIdx])

            val transformsText = NerfstudioFormatters.buildTransformsJson(frames, intr)
            val mat = JSONObject(transformsText).getJSONArray("frames").getJSONObject(0).getJSONArray("transform_matrix")
            assertEquals(1.2, mat.getJSONArray(0).getDouble(3), 1e-5)

            val segHandle = FileDirHandle(segDir)
            segHandle.writeText("transforms.json", "application/json", transformsText)
            segHandle.writeText("frames.csv", "text/csv", framesCsv)
            segHandle.writeText("points.ply", "application/octet-stream", NerfstudioFormatters.buildPointsPly(emptyList()))
            segHandle.writeText(
                "metadata.json",
                "application/json",
                NerfstudioFormatters.buildMetadataJson(
                    phoneModel = "Google Pixel 8 Pro",
                    androidVersion = "15",
                    androidSdkInt = 35,
                    appVersionName = "2.0",
                    appVersionCode = 2,
                    imageWidth = 1920,
                    imageHeight = 1080,
                    depthMode = "AUTOMATIC_RAW_DEPTH",
                    segmentIndex = 1,
                    createdIsoUtc = "2026-12-25T18:30:00Z",
                    settings = ScanSettings(),
                    photoCount = 1,
                    depthCount = 0,
                    anchorCorrected = true,
                ),
            )

            // 1. Without gps.csv (permission refused), scan MUST still PASS with 0 GPS points
            val noGpsRes = ScanVerifier.verifyScan(FileDirHandle(scanDir))
            assertTrue(noGpsRes.passed)
            assertEquals(0, noGpsRes.totalGpsPoints)
            assertNull(noGpsRes.bestGpsAccuracyMeters)

            // 2. With gps.csv present, verifier reports count and minimum horizontal accuracy
            val gpsCsv = NerfstudioFormatters.buildGpsCsv(
                listOf(
                    com.example.export.GpsRecord(900_000_000_000L, "2026-12-25T18:30:00.000Z", 37.0, -122.0, 10.0, 7.4f, 9.0f, 0.5f, 90f),
                    com.example.export.GpsRecord(901_000_000_000L, "2026-12-25T18:30:01.000Z", 37.0, -122.0, 10.0, 2.8f, 4.0f, 0.8f, 92f),
                    com.example.export.GpsRecord(902_000_000_000L, "2026-12-25T18:30:02.000Z", 37.0, -122.0, 10.0, 4.1f, 5.0f, 0.9f, 95f),
                )
            )
            segHandle.writeText("gps.csv", "text/csv", gpsCsv)

            val gpsRes = ScanVerifier.verifyScan(FileDirHandle(scanDir))
            assertTrue(gpsRes.passed)
            assertEquals(3, gpsRes.totalGpsPoints)
            assertEquals(2.8, gpsRes.bestGpsAccuracyMeters ?: -1.0, 1e-3)
            assertEquals(3, gpsRes.segmentReports.first().gpsPointCount)
            assertTrue("Summary should report GPS metrics, got: ${gpsRes.summary}", gpsRes.summary.contains("3 GPS pts (best ±2.8m)"))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun poseHistoryBoundedInterpolationRejectsGapsAndStaleTimestamps() {
        val history = PoseHistoryBuffer(maxEntries = 30)
        // Normal 50 ms spacing along +X
        history.record(1_000_000_000L, PoseData(0.0f, 0f, 0f, 0f, 0f, 0f, 1f))
        history.record(1_050_000_000L, PoseData(0.05f, 0f, 0f, 0f, 0f, 0f, 1f))
        // 2-second tracking pause/reset jump to x = 4.0 m
        history.record(3_050_000_000L, PoseData(4.0f, 0f, 0f, 0f, 0f, 0f, 1f))
        history.record(3_100_000_000L, PoseData(4.05f, 0f, 0f, 0f, 0f, 0f, 1f))

        // Inside valid 50 ms bracket -> interpolated accurately
        val ok = history.tryInterpolateAt(1_025_000_000L)
        assertEquals(0.025f, ok?.tx ?: -1f, 1e-4f)

        // Inside 2-second gap -> MUST return null instead of bogus mid-air pose!
        assertNull("Must reject interpolation across >200 ms gap", history.tryInterpolateAt(2_970_000_000L))

        // Stale timestamp 500 ms before oldest pose -> MUST return null
        assertNull("Must reject stale depth older than edge threshold", history.tryInterpolateAt(500_000_000L))

        // After clearing on pause/tracking loss -> MUST return null
        history.clear()
        assertNull(history.tryInterpolateAt(3_075_000_000L))
    }

    @Test
    fun transformPointMatchesQuaternionRotationWithoutAllocating() {
        val half = Math.toRadians(37.0) / 2.0
        // Rotation about a tilted axis plus translation
        val axisLen = Math.sqrt(1.0 + 4.0 + 9.0)
        val pose = PoseData(
            tx = 1.5f, ty = -0.4f, tz = 2.25f,
            qx = (sin(half) * 1.0 / axisLen).toFloat(),
            qy = (sin(half) * 2.0 / axisLen).toFloat(),
            qz = (sin(half) * 3.0 / axisLen).toFloat(),
            qw = cos(half).toFloat(),
        )
        val out = FloatArray(3)
        pose.transformPoint(0.3f, -1.2f, -2.5f, out)
        val (rx, ry, rz) = PoseData.rotateVector(pose.qx, pose.qy, pose.qz, pose.qw, 0.3f, -1.2f, -2.5f)
        assertEquals(rx + pose.tx, out[0], 1e-5f)
        assertEquals(ry + pose.ty, out[1], 1e-5f)
        assertEquals(rz + pose.tz, out[2], 1e-5f)

        // Must agree with the exported 4x4 matrix as well
        val m = pose.toRowMajorMatrix4x4()
        val mx = m[0][0] * 0.3 + m[0][1] * -1.2 + m[0][2] * -2.5 + m[0][3]
        assertEquals(mx.toFloat(), out[0], 1e-4f)
    }

    @Test
    fun poseHistoryReturnsCurrentPoseForDepthStampedWithCurrentFrame() {
        // Regression: the frame's own pose must be recorded before the depth lookup, otherwise
        // depth stamped with the current frame time gets the previous frame's pose.
        val history = PoseHistoryBuffer(maxEntries = 8)
        val prev = PoseData(0f, 0f, 0f, 0f, 0f, 0f, 1f)
        val current = PoseData(0.04f, 0f, 0f, 0f, 0f, 0f, 1f)
        history.record(1_000_000_000L, prev)
        history.record(1_033_000_000L, current)
        val looked = history.tryInterpolateAt(1_033_000_000L)
        assertEquals(current.tx, looked!!.tx, 1e-6f)
    }

    @Test
    fun transformsFlushBacksOffOnLongScans() {
        val flushed = (1..200).filter { com.example.capture.CaptureWriterPipeline.shouldFlushTransforms(it) }
        assertTrue("First photo must be flushed", 1 in flushed)
        assertTrue(listOf(5, 10, 50).all { it in flushed })
        assertFalse("After 50 photos, only every 25th is flushed", 55 in flushed)
        assertTrue(listOf(75, 100, 200).all { it in flushed })
        assertEquals(17, flushed.size)
    }

    @Test
    fun topDownSnapshotReusesCellsAndInstanceSnapshotReusesScratchArray() {
        val map = SparseVoxelMap()
        val settings = ScanSettings()
        val cam = PoseData(0f, 0f, 0f, 0f, 0f, 0f, 1f)
        for (i in 0 until 40) {
            map.observeWorldPoint(i * 0.1f + 0.05f, 0.05f, -2.05f, cam, savedPhotoNumber = 1)
        }
        val full = map.buildTopDownSnapshot(settings, emptyList(), cam, emptyList())
        assertEquals(40, full.cells.size)

        val moved = PoseData(1f, 0f, 3f, 0f, 0f, 0f, 1f)
        val path = listOf(0f to 0f, 1f to 3f)
        val reused = map.buildTopDownSnapshot(settings, path, moved, emptyList(), reuseCellsFrom = full)
        assertTrue("Cells must be reused, not rebuilt", reused.cells === full.cells)
        assertEquals(full.redCount, reused.redCount)
        assertEquals(1f, reused.cameraX, 1e-6f)
        assertEquals(3f, reused.cameraZ, 1e-6f)
        assertEquals(path, reused.pathPoints)

        val (first, count) = map.buildGlInstanceSnapshot(settings)
        assertEquals(40, count)
        assertTrue(first.size >= 40 * SparseVoxelMap.FLOATS_PER_INSTANCE)
        val (second, count2) = map.buildGlInstanceSnapshot(settings, reuse = first)
        assertTrue("Scratch array big enough must be reused", second === first)
        assertEquals(40, count2)

        // Empty map keeps returning the scratch array with a zero count
        map.clear()
        val (third, count3) = map.buildGlInstanceSnapshot(settings, reuse = first)
        assertTrue(third === first)
        assertEquals(0, count3)
    }

    @Test
    fun jumpWithNothingToCompareAgainstRecoversByPoseInsteadOfBlockingForever() {
        // Regression: right after Start (empty map) the controller reports depth as not
        // comparable, so a flagged jump clears once the pose is calm near the last good pose.
        val detector = TrackingJumpDetector()
        val p0 = PoseData(0f, 0f, 0f, 0f, 0f, 0f, 1f)
        val pJump = PoseData(1.2f, 0f, 0f, 0f, 0f, 0f, 1f)
        val pBack = PoseData(0.1f, 0f, 0f, 0f, 0f, 0f, 1f)
        detector.evaluate(p0, 1_000_000_000L, nowMs = 1000L, depthAgreement = null, depthAvailable = false)
        val jump = detector.evaluate(pJump, 1_050_000_000L, nowMs = 1050L, depthAgreement = null, depthAvailable = false)
        assertTrue(jump.isJumpActive)
        // ARCore snaps back; allow one settling frame, then two calm frames near the good pose
        detector.evaluate(pBack, 1_100_000_000L, nowMs = 1100L, depthAgreement = null, depthAvailable = false)
        detector.evaluate(pBack, 1_150_000_000L, nowMs = 1150L, depthAgreement = null, depthAvailable = false)
        val recovered = detector.evaluate(pBack, 1_200_000_000L, nowMs = 1200L, depthAgreement = null, depthAvailable = false)
        assertFalse("Must recover without depth-vs-map agreement", recovered.isJumpActive)
    }

    @Test
    fun locationLoggerLifecycleAndMalformedHeadingAreCrashSafe() {
        val shortRec = com.example.capture.LocationHeadingLogger.extractHeadingRecord(
            eventTimestampNs = 1L,
            values = floatArrayOf(),
        )
        assertEquals(1.0f, shortRec.qw, 1e-5f)

        val tempRoot = Files.createTempDirectory("scancapture_loc_crash").toFile()
        try {
            val segDir = File(tempRoot, "segment_001").apply { mkdirs() }
            val segDirs = SegmentDirs(
                segmentIndex = 1,
                segmentName = "segment_001",
                segmentDir = FileDirHandle(segDir),
                imagesDir = FileDirHandle(File(segDir, "images").apply { mkdirs() }),
                depthDir = FileDirHandle(File(segDir, "depth").apply { mkdirs() }),
                confidenceDir = FileDirHandle(File(segDir, "confidence").apply { mkdirs() }),
            )
            val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
            val logger = com.example.capture.LocationHeadingLogger(context)
            logger.startSegment(segDirs)
            logger.pauseSegment()
            logger.resumeSegment()
            logger.stopSegment()
            logger.stopSegment()
            logger.destroy()
            // Calling methods after destroy must remain completely safe
            logger.startSegment(segDirs)
            logger.stopSegment()
            logger.destroy()
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}
