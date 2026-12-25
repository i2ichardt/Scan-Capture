package com.example.capture

import com.example.data.DirHandle
import com.example.data.PoseData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Locale
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sqrt

data class SegmentCheckReport(
    val segmentName: String,
    val passed: Boolean,
    val transformsFrameCount: Int,
    val diskImageCount: Int,
    val depthFileCount: Int,
    val hasPointsPly: Boolean,
    val plyFilePathPresent: Boolean,
    val plyPointCount: Int,
    val poseJumpCount: Int,
    val longestGapSeconds: Double,
    val gapsOver25SecCount: Int,
    val exposureRangeLabel: String,
    val issues: List<String>,
    val gpsPointCount: Int = 0,
    val bestGpsAccuracyMeters: Double? = null,
)

data class ScanVerificationResult(
    val scanName: String,
    val passed: Boolean,
    val summary: String,
    val totalPhotosVerified: Int,
    val totalDepthVerified: Int,
    val totalPoseJumps: Int,
    val longestGapSeconds: Double,
    val totalPoints: Int,
    val allPlyPathsValid: Boolean,
    val exposureSummary: String,
    val segmentReports: List<SegmentCheckReport>,
    val totalGpsPoints: Int = 0,
    val bestGpsAccuracyMeters: Double? = null,
)

/**
 * Verifies a saved Nerfstudio scan on disk and reports:
 * - photos with depth (count & %)
 * - pose jumps
 * - longest photo gap (seconds)
 * - exposure range (EV stops, shutter, ISO)
 * - number of points in points.ply
 * - whether ply_file_path is present in transforms.json and exists on disk
 */
object ScanVerifier {

    suspend fun verifyScan(scanDir: DirHandle): ScanVerificationResult = withContext(Dispatchers.IO) {
        val segmentDirs = scanDir.listSubdirs()
            .filter { it.name.startsWith("segment_") }
            .ifEmpty { listOf(scanDir) }

        val reports = segmentDirs.map { verifySegment(it) }
        val totalPhotos = reports.sumOf { it.transformsFrameCount }
        val totalDepth = reports.sumOf { it.depthFileCount }
        val totalJumps = reports.sumOf { it.poseJumpCount }
        val longestGap = reports.maxOfOrNull { it.longestGapSeconds } ?: 0.0
        val totalPoints = reports.sumOf { it.plyPointCount }
        val totalGpsPoints = reports.sumOf { it.gpsPointCount }
        val bestGpsAcc = reports.mapNotNull { it.bestGpsAccuracyMeters }.minOrNull()
        val allPlyPathsValid = reports.isNotEmpty() && reports.all { it.plyFilePathPresent && it.hasPointsPly }
        val exposureSummary = reports.firstOrNull { it.exposureRangeLabel != "Not logged" }?.exposureRangeLabel
            ?: "Not logged"

        val allPassed = reports.isNotEmpty() && reports.all { it.passed } && totalPhotos > 0
        val depthPct = if (totalPhotos > 0) (totalDepth * 100) / totalPhotos else 0
        val gpsSummaryPart = if (totalGpsPoints > 0) {
            if (bestGpsAcc != null) {
                String.format(Locale.US, "%d GPS pts (best ±%.1fm)", totalGpsPoints, bestGpsAcc)
            } else {
                "$totalGpsPoints GPS pts"
            }
        } else {
            "0 GPS pts"
        }

        val summary = when {
            reports.isEmpty() -> "FAIL: No segments were found in ${scanDir.name}."
            totalPhotos == 0 -> "FAIL: Scan ${scanDir.name} has 0 saved photos."
            allPassed -> String.format(
                Locale.US,
                "PASS: %d photos (%d with depth, %d%%), %d pose jumps, longest gap %.1fs, %,d PLY points, %s, ply_file_path OK.",
                totalPhotos,
                totalDepth,
                depthPct,
                totalJumps,
                longestGap,
                totalPoints,
                gpsSummaryPart,
            )
            else -> {
                val issueCount = reports.sumOf { it.issues.size }
                "FAIL: Found $issueCount issue(s) across ${reports.size} segment(s) in ${scanDir.name}."
            }
        }

        ScanVerificationResult(
            scanName = scanDir.name,
            passed = allPassed,
            summary = summary,
            totalPhotosVerified = totalPhotos,
            totalDepthVerified = totalDepth,
            totalPoseJumps = totalJumps,
            longestGapSeconds = longestGap,
            totalPoints = totalPoints,
            allPlyPathsValid = allPlyPathsValid,
            exposureSummary = exposureSummary,
            segmentReports = reports,
            totalGpsPoints = totalGpsPoints,
            bestGpsAccuracyMeters = bestGpsAcc,
        )
    }

    fun verifySegment(segDir: DirHandle): SegmentCheckReport {
        val issues = mutableListOf<String>()

        val transformsText = segDir.readText("transforms.json")
        if (transformsText == null) {
            return SegmentCheckReport(
                segmentName = segDir.name,
                passed = false,
                transformsFrameCount = 0,
                diskImageCount = 0,
                depthFileCount = 0,
                hasPointsPly = segDir.fileExists("points.ply"),
                plyFilePathPresent = false,
                plyPointCount = 0,
                poseJumpCount = 0,
                longestGapSeconds = 0.0,
                gapsOver25SecCount = 0,
                exposureRangeLabel = "Not logged",
                issues = listOf("Missing transforms.json"),
            )
        }

        var transformsCount = 0
        var plyFilePathPresent = false
        var expectedPlyFileName = "points.ply"
        var largeMatrixStepJumps = 0
        val imagesDir = segDir.findSubdir("images")
        val diskImages = imagesDir?.listFileNames()
            ?.filter { it.endsWith(".jpg", ignoreCase = true) }
            ?.toSet() ?: emptySet()

        try {
            val root = JSONObject(transformsText)
            val cameraModel = root.optString("camera_model", "")
            if (cameraModel != "OPENCV") {
                issues.add("camera_model is '$cameraModel' (expected 'OPENCV')")
            }
            val plyPathVal = root.optString("ply_file_path", "")
            if (plyPathVal.isBlank()) {
                issues.add("Missing 'ply_file_path' in transforms.json")
            } else {
                plyFilePathPresent = true
                expectedPlyFileName = plyPathVal.substringAfterLast('/')
            }

            val w = root.optInt("w", 0)
            val h = root.optInt("h", 0)
            val flX = root.optDouble("fl_x", 0.0)
            val flY = root.optDouble("fl_y", 0.0)
            if (w <= 0 || h <= 0 || !flX.isFinite() || flX <= 0.0 || !flY.isFinite() || flY <= 0.0) {
                issues.add("Invalid camera intrinsics in transforms.json (w=$w, h=$h, fl_x=$flX, fl_y=$flY)")
            }

            val frames = root.optJSONArray("frames")
            if (frames == null) {
                issues.add("Missing 'frames' array in transforms.json")
            } else {
                transformsCount = frames.length()
                if (transformsCount == 0) {
                    issues.add("transforms.json contains 0 frames")
                }
                if (diskImages.size != transformsCount) {
                    issues.add(
                        "Photo count mismatch: transforms.json lists $transformsCount frame(s), " +
                            "but images/ contains ${diskImages.size} JPEG file(s)"
                    )
                }

                var prevTx = Double.NaN
                var prevTy = Double.NaN
                var prevTz = Double.NaN
                for (i in 0 until transformsCount) {
                    val frameObj = frames.getJSONObject(i)
                    val filePath = frameObj.optString("file_path", "")
                    if (!filePath.endsWith(".jpg", ignoreCase = true)) {
                        issues.add("Frame $i file_path '$filePath' does not end with .jpg")
                    }
                    val fileName = filePath.substringAfterLast('/')
                    // Use the folder listing fetched once above; asking the folder per photo is
                    // a full directory query each time on picked (SAF) folders.
                    if (imagesDir == null || fileName !in diskImages) {
                        issues.add("Missing photo file: $filePath")
                    } else if (!hasValidJpegHeader(imagesDir, fileName)) {
                        issues.add("Corrupted or empty JPEG file: $filePath")
                    }

                    // Validate 4x4 transform_matrix
                    val matJson = frameObj.optJSONArray("transform_matrix")
                    if (matJson == null || matJson.length() != 4) {
                        issues.add("Frame $i ($fileName): transform_matrix is not 4x4")
                    } else {
                        val mat = Array(4) { r ->
                            val rowJson = matJson.optJSONArray(r)
                            DoubleArray(4) { c ->
                                rowJson?.optDouble(c, Double.NaN) ?: Double.NaN
                            }
                        }
                        val matErr = PoseData.validateTransformMatrix(mat)
                        if (matErr != null) {
                            issues.add("Frame $i ($fileName): invalid matrix ($matErr)")
                        } else {
                            val tx = mat[0][3]
                            val ty = mat[1][3]
                            val tz = mat[2][3]
                            if (prevTx.isFinite()) {
                                val step = sqrt(
                                    (tx - prevTx) * (tx - prevTx) +
                                        (ty - prevTy) * (ty - prevTy) +
                                        (tz - prevTz) * (tz - prevTz)
                                )
                                if (step > 0.85) {
                                    largeMatrixStepJumps++
                                }
                            }
                            prevTx = tx
                            prevTy = ty
                            prevTz = tz
                        }
                    }

                    if (issues.size >= 15) {
                        issues.add("…stopped listing additional frame errors")
                        break
                    }
                }
            }
        } catch (e: Exception) {
            issues.add("transforms.json parse error: ${e.message}")
        }

        // Parse frames.csv for row count, pose_jump count, longest photo gap, and exposure range
        var csvPoseJumps = 0
        var longestGapSec = 0.0
        var gapsOver25 = 0
        var minEvProduct = Double.POSITIVE_INFINITY
        var maxEvProduct = 0.0
        var minExpNs = Long.MAX_VALUE
        var maxExpNs = 0L
        var minIso = Int.MAX_VALUE
        var maxIso = 0
        var exposureSamples = 0

        val framesCsv = segDir.readText("frames.csv")
        if (framesCsv == null) {
            issues.add("Missing frames.csv")
        } else {
            val lines = framesCsv.lineSequence().filter { it.isNotBlank() }.toList()
            val headerCols = lines.firstOrNull()?.split(',') ?: emptyList()
            val tsIdx = headerCols.indexOf("timestamp_ns").takeIf { it >= 0 } ?: 2
            val expIdx = headerCols.indexOf("exposure_time_ns")
            val isoIdx = headerCols.indexOf("iso")
            val jumpIdx = headerCols.indexOf("pose_jump")

            val dataRows = lines.drop(1)
            if (dataRows.size != transformsCount) {
                issues.add("frames.csv has ${dataRows.size} row(s), expected $transformsCount")
            }

            var prevTsNs = -1L
            for (row in dataRows) {
                val cols = row.split(',')
                val ts = cols.getOrNull(tsIdx)?.trim()?.toLongOrNull()
                if (ts != null) {
                    if (prevTsNs > 0L && ts > prevTsNs) {
                        val gapSec = (ts - prevTsNs) / 1_000_000_000.0
                        if (gapSec > longestGapSec) longestGapSec = gapSec
                        if (gapSec > 2.5) gapsOver25++
                    }
                    prevTsNs = ts
                }
                if (jumpIdx >= 0 && cols.getOrNull(jumpIdx)?.trim() == "1") {
                    csvPoseJumps++
                }
                val exp = if (expIdx >= 0) cols.getOrNull(expIdx)?.trim()?.toLongOrNull() else null
                val iso = if (isoIdx >= 0) cols.getOrNull(isoIdx)?.trim()?.toIntOrNull() else null
                if (exp != null && exp > 0L && iso != null && iso > 0) {
                    val product = exp.toDouble() * iso.toDouble()
                    if (product < minEvProduct) minEvProduct = product
                    if (product > maxEvProduct) maxEvProduct = product
                    if (exp < minExpNs) minExpNs = exp
                    if (exp > maxExpNs) maxExpNs = exp
                    if (iso < minIso) minIso = iso
                    if (iso > maxIso) maxIso = iso
                    exposureSamples++
                }
            }
        }

        val exposureLabel = if (exposureSamples > 0 && minEvProduct > 0.0 && maxEvProduct >= minEvProduct) {
            val stops = ln(maxEvProduct / minEvProduct) / ln(2.0)
            val minExpMs = minExpNs / 1_000_000.0
            val maxExpMs = maxExpNs / 1_000_000.0
            String.format(
                Locale.US,
                "%.2f stops (%.1f–%.1f ms, ISO %d–%d)",
                stops,
                minExpMs,
                maxExpMs,
                minIso,
                maxIso,
            )
        } else {
            "Not logged"
        }

        // Check metadata.json
        val metadataText = segDir.readText("metadata.json")
        if (metadataText == null) {
            issues.add("Missing metadata.json")
        } else {
            try {
                JSONObject(metadataText)
            } catch (e: Exception) {
                issues.add("Invalid metadata.json: ${e.message}")
            }
        }

        // Check points.ply and parse exact vertex count
        val hasPointsPly = segDir.fileExists(expectedPlyFileName)
        var plyPointCount = 0
        if (!hasPointsPly) {
            issues.add("Missing $expectedPlyFileName")
        } else {
            val headerInfo = parsePlyHeader(segDir, expectedPlyFileName)
            if (!headerInfo.first) {
                issues.add("$expectedPlyFileName does not have a valid PLY header")
            } else {
                plyPointCount = headerInfo.second
            }
        }

        // Check depth & confidence PNGs if depth_info.csv is present
        val depthDir = segDir.findSubdir("depth")
        val confDir = segDir.findSubdir("confidence")
        val depthFiles = depthDir?.listFileNames()?.filter { it.endsWith(".png", ignoreCase = true) }
            ?: emptyList()
        val depthCsv = segDir.readText("depth_info.csv")
        if (depthCsv != null) {
            val depthRows = depthCsv.lineSequence().drop(1).filter { it.isNotBlank() }.toList()
            if (depthRows.size != depthFiles.size) {
                issues.add("depth_info.csv lists ${depthRows.size} depth frame(s), but depth/ has ${depthFiles.size}")
            }
            for (fileName in depthFiles.take(10)) {
                if (depthDir != null && !hasValidPngHeader(depthDir, fileName)) {
                    issues.add("Invalid PNG header in depth/$fileName")
                }
                if (confDir == null || !confDir.fileExists(fileName)) {
                    issues.add("Missing matching confidence/$fileName")
                } else if (!hasValidPngHeader(confDir, fileName)) {
                    issues.add("Invalid PNG header in confidence/$fileName")
                }
            }
        }

        // Optional GPS log parsing (absent if user declined location permission or pre-GPS scan)
        var gpsPointCount = 0
        var bestGpsAcc: Double? = null
        val gpsCsv = segDir.readText("gps.csv")
        if (gpsCsv != null) {
            val lines = gpsCsv.lineSequence().filter { it.isNotBlank() }.toList()
            val headerCols = lines.firstOrNull()?.split(',') ?: emptyList()
            val accIdx = headerCols.indexOf("horizontal_accuracy_m").takeIf { it >= 0 } ?: 5
            val dataRows = lines.drop(1)
            gpsPointCount = dataRows.size
            for (row in dataRows) {
                val cols = row.split(',')
                val acc = cols.getOrNull(accIdx)?.trim()?.toDoubleOrNull()
                if (acc != null && acc.isFinite() && acc > 0.0) {
                    if (bestGpsAcc == null || acc < bestGpsAcc) {
                        bestGpsAcc = acc
                    }
                }
            }
        }

        return SegmentCheckReport(
            segmentName = segDir.name,
            passed = issues.isEmpty() && transformsCount > 0,
            transformsFrameCount = transformsCount,
            diskImageCount = diskImages.size,
            depthFileCount = depthFiles.size,
            hasPointsPly = hasPointsPly,
            plyFilePathPresent = plyFilePathPresent,
            plyPointCount = plyPointCount,
            poseJumpCount = max(csvPoseJumps, largeMatrixStepJumps),
            longestGapSeconds = longestGapSec,
            gapsOver25SecCount = gapsOver25,
            exposureRangeLabel = exposureLabel,
            issues = issues,
            gpsPointCount = gpsPointCount,
            bestGpsAccuracyMeters = bestGpsAcc,
        )
    }

    private fun parsePlyHeader(dir: DirHandle, fileName: String): Pair<Boolean, Int> {
        return try {
            dir.openInputStream(fileName)?.bufferedReader(Charsets.US_ASCII)?.use { reader ->
                val firstLine = reader.readLine() ?: return false to 0
                if (firstLine.trim() != "ply") return false to 0
                var count = 0
                for (i in 0 until 24) {
                    val line = reader.readLine() ?: break
                    val trimmed = line.trim()
                    if (trimmed.startsWith("element vertex ")) {
                        count = trimmed.removePrefix("element vertex ").trim().toIntOrNull() ?: 0
                    }
                    if (trimmed == "end_header") {
                        return true to count
                    }
                }
                true to count
            } ?: (false to 0)
        } catch (_: Exception) {
            false to 0
        }
    }

    private fun hasValidJpegHeader(dir: DirHandle, fileName: String): Boolean {
        return try {
            dir.openInputStream(fileName)?.use { stream ->
                val b0 = stream.read()
                val b1 = stream.read()
                b0 == 0xFF && b1 == 0xD8
            } ?: false
        } catch (_: Exception) {
            false
        }
    }

    private fun hasValidPngHeader(dir: DirHandle, fileName: String): Boolean {
        return try {
            dir.openInputStream(fileName)?.use { stream ->
                val header = ByteArray(4)
                stream.read(header) == 4 &&
                    header[0] == 0x89.toByte() &&
                    header[1] == 0x50.toByte() &&
                    header[2] == 0x4E.toByte() &&
                    header[3] == 0x47.toByte()
            } ?: false
        } catch (_: Exception) {
            false
        }
    }
}
